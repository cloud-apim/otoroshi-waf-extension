package com.cloud.apim.otoroshi.extensions.waf.security

import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.atomic.AtomicLong
import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/** What was decided about one caller, for every node to follow: a ban, or a place on the allowlist. */
trait SharedEntry {
  def ref: IdentityRef
  /** When it was last decided on. */
  def decidedAt: Long
  def expired(now: Long): Boolean
  def json: JsValue
}

/**
 * A decision of this node on its way to the shared state: an entry, or the end of one.
 *
 * @param entry       the entry to hold, none when it was lifted
 * @param at          when it was decided
 * @param sharedUntil for an extension, the end of the entry it extends, as the shared state has it
 */
private[security] final class PendingWrite[A <: SharedEntry](val entry: Option[A], val at: Long, val sharedUntil: Option[Long] = None) {

  @volatile var failed: Boolean = false

  /** The last reading of the shared state started when it got there. Only a later one shows it for sure. */
  @volatile var writtenAt: Long = PendingWrite.notYet

  /** Whether it still holds against what a reading shows of its caller, or the shared state has the last word. */
  def holds(stored: Option[A], reading: Long, now: Long): Boolean =
    if (entry.exists(_.expired(now))) false
    else if (!failed) writtenAt >= reading
    else if (stored.exists(_.decidedAt > at)) false // another node has decided since
    else if (entry.isEmpty) stored.isDefined
    // the entry this one extends is not there any more: lifted elsewhere, unless it just ended
    else stored.isDefined || sharedUntil.forall(_ <= now)
}

private[security] object PendingWrite {
  val notYet: Long = Long.MaxValue
}

private[security] object CallerFields {

  /** The fields one caller has in a hash of identities: several, when its IPv6 address was written in several ways. */
  def of(store: SharedStateStore, hashKey: String, ref: IdentityRef)(using ec: ExecutionContext): Future[Seq[String]] =
    if (ref.kind != IdentityRef.Ip || !ref.value.contains(':')) Seq(ref.key).vfuture
    else
      store.hgetall(hashKey).map { all =>
        (ref.key +: all.keys.filter(k => IdentityRef.parse(k).exists(_.caller == ref.caller)).toSeq).distinct
      }
}

/**
 * A register of callers that every node of the cluster follows.
 *
 * Three properties matter more than anything else here.
 *
 * **Reads never touch the datastore.** `check` answers from a node-local map, because it sits on
 * the request path. The map is rebuilt off the request path by [[refresh]].
 *
 * **Writes are immediately visible on the node that decides.** It follows them on the very next
 * request; other nodes pick them up within one refresh interval. Otoroshi's datastore abstraction has
 * no pub/sub, so that bounded staleness is the honest trade — a few seconds of lag on propagation, in
 * exchange for zero I/O per request.
 *
 * **What could not be written is not forgotten.** A decision holds on the node that took it through
 * the refreshes, and is written again by each of them until it is.
 *
 * @param what       what the register is, for the logs
 * @param maxPending how many decisions are kept for a shared state that cannot be written
 */
abstract class SharedRegister[A <: SharedEntry](
    hashKey: String,
    store: SharedStateStore,
    logger: Logger,
    what: String,
    read: JsValue => Option[A],
    maxPending: Int
)(using ec: ExecutionContext) {

  /** By caller, see [[IdentityRef.caller]]. */
  protected val cache          = new TrieMap[String, A]()

  // what this node decided and no reading of the shared state has shown yet, by caller. Changed under
  // the lock, with the cache: a refresh must not see one without the other
  protected val pending        = new mutable.HashMap[String, PendingWrite[A]]()
  private val readings         = new AtomicLong(0L)
  private var lastMerged: Long = 0L

  @volatile var lastRefresh: Long         = 0L
  @volatile var lastError: Option[String] = None

  // the caller passes one hash key rather than a key per entry: refreshing is a single HGETALL
  // instead of a KEYS scan followed by N GETs, which is the difference between usable and unusable
  // on a real redis

  // -----------------------------------------------------------------------------------------------
  // request path — local only, no i/o
  // -----------------------------------------------------------------------------------------------

  /** The entry that applies to this caller, if any. */
  def check(identity: ClientIdentity): Option[A] = {
    val now = System.currentTimeMillis()
    identity.refs.iterator.flatMap(ref => cache.get(ref.caller)).find(!_.expired(now))
  }

  def check(ref: IdentityRef): Option[A] =
    cache.get(ref.caller).filterNot(_.expired(System.currentTimeMillis()))

  def size: Int = cache.size

  // -----------------------------------------------------------------------------------------------
  // writes
  // -----------------------------------------------------------------------------------------------

  /** Applies a decision on this node, then sends it: the node that decided enforces it at once, whatever redis does. */
  protected def decide(ref: IdentityRef, write: PendingWrite[A])(op: => Future[Unit]): Future[Try[Unit]] = synchronized {
    write.entry.fold(cache.remove(ref.caller))(cache.put(ref.caller, _))
    // past the limit it is applied and sent all the same, but the next refresh may undo it
    if (pending.contains(ref.caller) || pending.size < maxPending) pending.put(ref.caller, write)
    send(Seq(write))(op)
  }

  protected def send(writes: Seq[PendingWrite[A]])(op: => Future[Unit]): Future[Try[Unit]] = {
    writes.foreach(_.failed = false)
    // a redis nobody can connect to throws, before there is a future to fail
    Future.fromTry(Try(op)).flatten.transform { result =>
      if (result.isSuccess) writes.foreach(_.writtenAt = readings.get()) else writes.foreach(_.failed = true)
      Success(result)
    }
  }

  protected def share(entry: A): Future[Unit] = store.hset(hashKey, entry.ref.key, Json.stringify(entry.json))

  /** Takes an entry away. When it could not be shared, it is away on this node alone until it is. */
  protected def lift(ref: IdentityRef): Future[Try[Unit]] = {
    // after the entry it lifts, should the clock of the node that gave it be ahead
    val at = cache.get(ref.caller).fold(0L)(_.decidedAt).max(System.currentTimeMillis())
    decide(ref, new PendingWrite[A](None, at))(CallerFields.of(store, hashKey, ref).flatMap(store.hdel(hashKey, _)))
  }

  // -----------------------------------------------------------------------------------------------
  // off the request path
  // -----------------------------------------------------------------------------------------------

  /**
   * Rebuilds the local view and prunes what has expired.
   *
   * A hash field carries no ttl of its own, so expiry lives in the entry and is enforced here and
   * on every read. That is deliberate: it keeps an entry auditable right up to the moment it lapses,
   * instead of having it vanish from redis with no trace.
   *
   * What this node decided and could not write is kept, and written again.
   */
  def refresh(): Future[Int] = {
    val now     = System.currentTimeMillis()
    val reading = readings.incrementAndGet()
    store
      .hgetall(hashKey)
      .flatMap { raw =>
        val size = merge(raw.values.toSeq.flatMap(v => Try(Json.parse(v)).toOption.flatMap(read)), reading, now)
        lastRefresh = now
        lastError = None
        size
      }
      .recover { case err: Throwable =>
        // keep serving what we have: a redis that blinked is no reason to forget who is banned, or who must not be
        lastError = Some(err.getMessage)
        logger.warn(s"could not refresh the $what, keeping ${cache.size} local entries", err)
        synchronized(pending.filterInPlace((_, write) => !write.entry.exists(_.expired(now))))
        cache.size
      }
  }

  private def merge(entries: Seq[A], reading: Long, now: Long): Future[Int] = synchronized {
    // a slow reading may end after one that started later, and knows less
    if (reading < lastMerged) cache.size.vfuture
    else {
      lastMerged = reading
      // two entries for one caller, its address written in two ways: the last decision counts
      val byCaller        = entries.groupBy(_.ref.caller)
      val stored          = byCaller.map { case (caller, all) => (caller, all.maxBy(_.decidedAt)) }
      pending.filterInPlace((caller, write) => write.holds(stored.get(caller), reading, now))
      val (live, expired) = stored.partition { case (_, entry) => !entry.expired(now) }
      val held            = pending.foldLeft(live) { case (acc, (caller, write)) => write.entry.fold(acc - caller)(acc.updated(caller, _)) }
      cache.keySet.diff(held.keySet).foreach(cache.remove)
      held.foreach { case (caller, entry) => cache.put(caller, entry) }

      val late            = pending.toSeq.filter(_._2.failed)
      val lifted          = late.filter(_._2.entry.isEmpty)
      // an expired entry is left there when a decision waits: the one that replaces it may be on its way
      val gone            = (expired.keys.filterNot(pending.contains) ++ lifted.map(_._1)).toSeq.flatMap(byCaller).map(_.ref.key)
      val removal         = if (gone.isEmpty) Seq.empty else Seq(send(lifted.map(_._2).distinct)(store.hdel(hashKey, gone)))
      val again           = late.flatMap { case (_, write) => write.entry.map(entry => send(Seq(write))(share(entry))) }
      Future.sequence(removal ++ again).map { results =>
        results.collectFirst { case Failure(err) => err } match {
          case Some(err)             => logger.warn(s"could not write to the shared $what, trying again at the next refresh", err)
          case None if late.nonEmpty => logger.info(s"shared ${late.size} decisions on the $what that had to wait")
          case _                     => ()
        }
        held.size
      }
    }
  }
}
