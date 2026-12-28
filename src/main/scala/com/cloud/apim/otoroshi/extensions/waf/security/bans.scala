package com.cloud.apim.otoroshi.extensions.waf.security

import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.atomic.AtomicLong
import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

final case class BanEntry(
    ref: IdentityRef,
    reason: String,
    tags: Seq[String],
    score: Int,
    issuedAt: Long,
    until: Long,
    issuedBy: String,
    /** What the detectors contributed, when a scored decision issued this ban. */
    signals: JsValue = JsArray(Seq.empty),
    /**
     * What the caller actually did, copied from the incident at the moment of the ban.
     *
     * A copy rather than a lookup because the two have different lifetimes: an incident is evicted
     * after the correlation window, and a ban routinely outlives it. Without this, a ban issued an
     * hour ago has nothing behind it by the time anyone asks why.
     */
    timeline: Seq[IncidentEvent] = Seq.empty,
    /** Set the first time an operator touches a ban the fabric issued, and never unset. */
    lastAction: Option[String] = None,
    lastActionBy: Option[String] = None,
    lastActionAt: Option[Long] = None,
    /** The workspace of the global preset table a ban was asked from, when it was asked from one. */
    workspace: Option[String] = None
) {
  def expired(now: Long): Boolean = until <= now
  def remainingMs(now: Long): Long = math.max(0L, until - now)

  /** When it was last decided on, by whoever issued it or by the operator who touched it since. */
  def decidedAt: Long = lastActionAt.fold(issuedAt)(math.max(issuedAt, _))

  /**
   * Pushes the end further out.
   *
   * Measured from whichever is later, now or the current expiry, so extending a ban that lapsed
   * while the operator was reading it does not silently give the caller the elapsed time back.
   */
  def extendedBy(duration: FiniteDuration, by: String, now: Long): BanEntry = copy(
    until = math.max(now, until) + duration.toMillis,
    lastAction = Some("extended"),
    lastActionBy = Some(by),
    lastActionAt = Some(now)
  )

  def json: JsValue = Json.obj(
    "ref"            -> ref.json,
    "key"            -> ref.key,
    "reason"         -> reason,
    "tags"           -> tags,
    "score"          -> score,
    "issued_at"      -> issuedAt,
    "until"          -> until,
    "issued_by"      -> issuedBy,
    "signals"        -> signals,
    "timeline"       -> JsArray(timeline.map(_.json)),
    "last_action"    -> lastAction,
    "last_action_by" -> lastActionBy,
    "last_action_at" -> lastActionAt
  ) ++ workspace.fold(Json.obj())(ws => Json.obj("workspace" -> ws))
}

object BanEntry {
  def read(json: JsValue): Option[BanEntry] = Try {
    BanEntry(
      ref = IdentityRef(
        (json \ "ref" \ "kind").as[String],
        (json \ "ref" \ "value").as[String]
      ),
      reason = (json \ "reason").asOpt[String].getOrElse(""),
      tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty),
      score = (json \ "score").asOpt[Int].getOrElse(0),
      issuedAt = (json \ "issued_at").asOpt[Long].getOrElse(0L),
      until = (json \ "until").asOpt[Long].getOrElse(0L),
      issuedBy = (json \ "issued_by").asOpt[String].getOrElse("unknown"),
      signals = (json \ "signals").asOpt[JsValue].getOrElse(JsArray(Seq.empty)),
      timeline = (json \ "timeline").asOpt[JsArray].map(_.value.toSeq).getOrElse(Seq.empty).flatMap(IncidentEvent.read),
      lastAction = (json \ "last_action").asOpt[String],
      lastActionBy = (json \ "last_action_by").asOpt[String],
      lastActionAt = (json \ "last_action_at").asOpt[Long],
      workspace = (json \ "workspace").asOpt[String]
    )
  }.toOption
}

/**
 * What happened when something asked for a ban.
 *
 * Modelled rather than reduced to `Option[BanEntry]` because the two outcomes are not "worked" and
 * "failed": a refusal is a decision the operator made earlier, and the caller usually wants to say
 * so — in a log line, in an api response, or by not consuming a counter.
 */
sealed trait BanOutcome {
  def entry: Option[BanEntry]
  def issued: Boolean = entry.isDefined
  def json: JsValue
}

object BanOutcome {
  final case class Issued(ban: BanEntry) extends BanOutcome {
    override def entry: Option[BanEntry] = Some(ban)
    override def json: JsValue           = Json.obj("done" -> true, "ban" -> ban.json)
  }
  final case class Allowlisted(allow: AllowlistEntry) extends BanOutcome {
    override def entry: Option[BanEntry] = None
    override def json: JsValue           =
      Json.obj("done" -> false, "refused" -> "allowlisted", "allowlist" -> allow.json)
  }
}

/**
 * A decision of this node on its way to the shared state: a ban, or the end of one.
 *
 * @param ban         the ban to hold, none when it was lifted
 * @param at          when it was decided
 * @param sharedUntil for an extension, the end of the ban it extends, as the shared state has it
 */
private[security] final class PendingWrite(val ban: Option[BanEntry], val at: Long, val sharedUntil: Option[Long] = None) {

  @volatile var failed: Boolean = false

  /** The last reading of the shared state started when it got there. Only a later one shows it for sure. */
  @volatile var writtenAt: Long = PendingWrite.notYet

  /** Whether it still holds against what a reading shows of its caller, or the shared state has the last word. */
  def holds(stored: Option[BanEntry], reading: Long, now: Long): Boolean =
    if (ban.exists(_.expired(now))) false
    else if (!failed) writtenAt >= reading
    else if (stored.exists(_.decidedAt > at)) false // another node has decided since
    else if (ban.isEmpty) stored.isDefined
    // the ban this one extends is not there any more: lifted elsewhere, unless it just ended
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
 * A cluster-wide ban registry.
 *
 * Three properties matter more than anything else here.
 *
 * **Reads never touch the datastore.** `check` answers from a node-local map, because it sits on
 * the request path and the whole point of a ban is to be cheaper than the inspection it replaces.
 * The map is rebuilt off the request path by [[refresh]].
 *
 * **Writes are immediately visible on the issuing node.** A node that bans an address enforces it
 * on the very next request; other nodes pick it up within one refresh interval. Otoroshi's
 * datastore abstraction has no pub/sub, so that bounded staleness is the honest trade — a few
 * seconds of lag on propagation, in exchange for zero I/O per request.
 *
 * **What could not be written is not forgotten.** A ban or an unban holds on the node that decided
 * it through the refreshes, and is written again by each of them until it is.
 *
 * `allowlisted` is consulted here rather than at each of the five places that issue a ban, because
 * "this caller is never banned" is only worth promising if it holds on every path — including the
 * ones added later.
 */
class BanStore(
    hashKey: String,
    store: SharedStateStore,
    nodeId: String,
    logger: Logger,
    allowlisted: IdentityRef => Option[AllowlistEntry] = _ => None,
    /** How many decisions are kept for a shared state that cannot be written. */
    maxPending: Int = 10000
)(using ec: ExecutionContext) {

  /** By caller, see [[IdentityRef.caller]]. */
  private val cache = new TrieMap[String, BanEntry]()

  // what this node decided and no reading of the shared state has shown yet, by caller. Changed under
  // the lock, with the cache: a refresh must not see one without the other
  private val pending          = new mutable.HashMap[String, PendingWrite]()
  private val readings         = new AtomicLong(0L)
  private var lastMerged: Long = 0L

  @volatile var lastRefresh: Long         = 0L
  @volatile var lastError: Option[String] = None

  /** Told about every ban this node issues, whoever asked for it: the alerting listens here (OPS-6). */
  @volatile var onIssued: BanEntry => Unit = _ => ()

  // the caller passes one hash key rather than a key per ban: refreshing is a single HGETALL
  // instead of a KEYS scan followed by N GETs, which is the difference between usable and unusable
  // on a real redis

  // -----------------------------------------------------------------------------------------------
  // request path — local only, no i/o
  // -----------------------------------------------------------------------------------------------

  /** The ban that applies to this caller, if any. */
  def check(identity: ClientIdentity): Option[BanEntry] = {
    val now = System.currentTimeMillis()
    identity.refs.iterator.flatMap(ref => cache.get(ref.caller)).find(!_.expired(now))
  }

  def check(ref: IdentityRef): Option[BanEntry] =
    cache.get(ref.caller).filterNot(_.expired(System.currentTimeMillis()))

  def size: Int = cache.size

  def all: Seq[BanEntry] = {
    val now = System.currentTimeMillis()
    cache.values.filterNot(_.expired(now)).toSeq.sortBy(-_.issuedAt)
  }

  // -----------------------------------------------------------------------------------------------
  // writes
  // -----------------------------------------------------------------------------------------------

  /** Applies a decision on this node, then sends it: the node that decided enforces it at once, whatever redis does. */
  private def decide(ref: IdentityRef, write: PendingWrite)(op: => Future[Unit]): Future[Try[Unit]] = synchronized {
    write.ban.fold(cache.remove(ref.caller))(cache.put(ref.caller, _))
    // past the limit it is applied and sent all the same, but the next refresh may undo it
    if (pending.contains(ref.caller) || pending.size < maxPending) pending.put(ref.caller, write)
    send(Seq(write))(op)
  }

  private def send(writes: Seq[PendingWrite])(op: => Future[Unit]): Future[Try[Unit]] = {
    writes.foreach(_.failed = false)
    // a redis nobody can connect to throws, before there is a future to fail
    Future.fromTry(Try(op)).flatten.transform { result =>
      if (result.isSuccess) writes.foreach(_.writtenAt = readings.get()) else writes.foreach(_.failed = true)
      Success(result)
    }
  }

  private def share(entry: BanEntry): Future[Unit] = store.hset(hashKey, entry.ref.key, Json.stringify(entry.json))

  def ban(
      ref: IdentityRef,
      duration: FiniteDuration,
      reason: String,
      tags: Seq[String] = Seq.empty,
      score: Int = 0,
      signals: JsValue = JsArray(Seq.empty),
      timeline: Seq[IncidentEvent] = Seq.empty,
      issuedBy: Option[String] = None,
      workspace: Option[String] = None
  ): Future[BanOutcome] = allowlisted(ref) match {
    case Some(allow) =>
      logger.info(s"refused to ban ${ref.key}: allowlisted — ${allow.reason}")
      BanOutcome.Allowlisted(allow).vfuture
    case None        =>
      val now   = System.currentTimeMillis()
      val entry = BanEntry(
        ref = ref,
        reason = reason,
        tags = tags,
        score = score,
        issuedAt = now,
        until = now + duration.toMillis,
        issuedBy = issuedBy.getOrElse(nodeId),
        signals = signals,
        timeline = timeline,
        workspace = workspace
      )
      val sent  = decide(ref, new PendingWrite(Some(entry), entry.decidedAt))(share(entry))
      scala.util.Try(onIssued(entry)).failed.foreach(e => logger.error("a ban listener failed", e))
      sent.map { result =>
        result match {
          case Success(_)   => logger.info(s"banned ${ref.key} for ${duration.toSeconds}s — $reason")
          case Failure(err) => logger.error(s"could not share the ban on ${ref.key}, it stays local to this node until it is", err)
        }
        BanOutcome.Issued(entry)
      }
  }

  /**
   * Pushes an existing ban's expiry out.
   *
   * Nothing is created if there is no live ban to extend: an operator who extends a ban that just
   * lapsed should be told it lapsed, not handed a fresh one they did not ask for.
   */
  def extend(ref: IdentityRef, duration: FiniteDuration, by: String): Future[Option[BanEntry]] = synchronized {
    val now = System.currentTimeMillis()
    cache.get(ref.caller).filterNot(_.expired(now)) match {
      case None          => Option.empty[BanEntry].vfuture
      case Some(current) =>
        val next        = current.extendedBy(duration, by, now)
        val sharedUntil = pending.get(ref.caller) match {
          case Some(write) if write.writtenAt == PendingWrite.notYet => write.sharedUntil
          case _                                                     => Some(current.until)
        }
        decide(ref, new PendingWrite(Some(next), next.decidedAt, sharedUntil))(share(next)).map { result =>
          result.failed.foreach(err => logger.error(s"could not share the extended ban on ${ref.key}, it stays local to this node until it is", err))
          Some(next)
        }
    }
  }

  /** True once it is shared. When it could not be, the caller is let through on this node alone until it is. */
  def unban(ref: IdentityRef): Future[Boolean] = {
    // after the ban it lifts, should the clock of the node that issued it be ahead
    val at = cache.get(ref.caller).fold(0L)(_.decidedAt).max(System.currentTimeMillis())
    decide(ref, new PendingWrite(None, at))(CallerFields.of(store, hashKey, ref).flatMap(store.hdel(hashKey, _))).map { result =>
      result.failed.foreach(err => logger.error(s"could not share that ${ref.key} is not banned any more, it stays local to this node until it is", err))
      result.isSuccess
    }
  }

  def unbanAll(): Future[Long] = synchronized {
    val removed = cache.size.toLong
    val write   = new PendingWrite(None, cache.values.map(_.decidedAt).foldLeft(System.currentTimeMillis())(math.max))
    // one decision for them all, so as many of them as there were bans
    (cache.keys ++ pending.keys).toSeq.foreach(caller => pending.put(caller, write))
    cache.clear()
    send(Seq(write))(store.del(hashKey)).map { result =>
      result.failed.foreach(err => logger.error("could not share that every ban is lifted, it stays local to this node until it is", err))
      removed
    }
  }

  // -----------------------------------------------------------------------------------------------
  // off the request path
  // -----------------------------------------------------------------------------------------------

  /**
   * Rebuilds the local view and prunes what has expired.
   *
   * A hash field carries no ttl of its own, so expiry lives in the entry and is enforced here and
   * on every read. That is deliberate: it keeps a ban auditable right up to the moment it lapses,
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
        val size = merge(raw.values.toSeq.flatMap(v => Try(Json.parse(v)).toOption.flatMap(BanEntry.read)), reading, now)
        lastRefresh = now
        lastError = None
        size
      }
      .recover { case err: Throwable =>
        // keep serving what we have — dropping the list because redis blinked would silently
        // readmit every banned caller at once
        lastError = Some(err.getMessage)
        logger.warn(s"could not refresh the ban list, keeping ${cache.size} local entries", err)
        synchronized(pending.filterInPlace((_, write) => !write.ban.exists(_.expired(now))))
        cache.size
      }
  }

  private def merge(entries: Seq[BanEntry], reading: Long, now: Long): Future[Int] = synchronized {
    // a slow reading may end after one that started later, and knows less
    if (reading < lastMerged) cache.size.vfuture
    else {
      lastMerged = reading
      // two entries for one caller, its address written in two ways: the last decision counts
      val byCaller        = entries.groupBy(_.ref.caller)
      val stored          = byCaller.map { case (caller, all) => (caller, all.maxBy(_.decidedAt)) }
      pending.filterInPlace((caller, write) => write.holds(stored.get(caller), reading, now))
      val (live, expired) = stored.partition { case (_, entry) => !entry.expired(now) }
      val held            = pending.foldLeft(live) { case (acc, (caller, write)) => write.ban.fold(acc - caller)(acc.updated(caller, _)) }
      cache.keySet.diff(held.keySet).foreach(cache.remove)
      held.foreach { case (caller, entry) => cache.put(caller, entry) }

      val late            = pending.toSeq.filter(_._2.failed)
      val lifted          = late.filter(_._2.ban.isEmpty)
      // an expired ban is left there when a decision waits: the ban that replaces it may be on its way
      val gone            = (expired.keys.filterNot(pending.contains) ++ lifted.map(_._1)).toSeq.flatMap(byCaller).map(_.ref.key)
      val removal         = if (gone.isEmpty) Seq.empty else Seq(send(lifted.map(_._2).distinct)(store.hdel(hashKey, gone)))
      val again           = late.flatMap { case (_, write) => write.ban.map(entry => send(Seq(write))(share(entry))) }
      Future.sequence(removal ++ again).map { results =>
        results.collectFirst { case Failure(err) => err } match {
          case Some(err)             => logger.warn("could not write to the shared ban list, trying again at the next refresh", err)
          case None if late.nonEmpty => logger.info(s"shared ${late.size} decisions on bans that had to wait")
          case _                     => ()
        }
        held.size
      }
    }
  }

  def status: JsValue = Json.obj(
    "bans"         -> cache.size,
    "last_refresh" -> lastRefresh,
    "last_error"   -> lastError,
    "node"         -> nodeId
  )
}
