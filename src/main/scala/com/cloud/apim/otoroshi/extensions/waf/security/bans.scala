package com.cloud.apim.otoroshi.extensions.waf.security

import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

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
) extends SharedEntry {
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
 * A cluster-wide ban registry.
 *
 * How the nodes share it is in [[SharedRegister]]. Its reads are local because the whole point of a ban
 * is to be cheaper than the inspection it replaces.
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
)(using ec: ExecutionContext)
    extends SharedRegister[BanEntry](hashKey, store, logger, "ban list", BanEntry.read, maxPending) {

  /** Told about every ban this node issues, whoever asked for it: the alerting listens here (OPS-6). */
  @volatile var onIssued: BanEntry => Unit = _ => ()

  def all: Seq[BanEntry] = {
    val now = System.currentTimeMillis()
    cache.values.filterNot(_.expired(now)).toSeq.sortBy(-_.issuedAt)
  }

  // -----------------------------------------------------------------------------------------------
  // writes
  // -----------------------------------------------------------------------------------------------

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
  def unban(ref: IdentityRef): Future[Boolean] =
    lift(ref).map { result =>
      result.failed.foreach(err => logger.error(s"could not share that ${ref.key} is not banned any more, it stays local to this node until it is", err))
      result.isSuccess
    }

  def unbanAll(): Future[Long] = synchronized {
    val removed = cache.size.toLong
    val write   = new PendingWrite[BanEntry](None, cache.values.map(_.decidedAt).foldLeft(System.currentTimeMillis())(math.max))
    // one decision for them all, so as many of them as there were bans
    (cache.keys ++ pending.keys).toSeq.foreach(caller => pending.put(caller, write))
    cache.clear()
    send(Seq(write))(store.del(hashKey)).map { result =>
      result.failed.foreach(err => logger.error("could not share that every ban is lifted, it stays local to this node until it is", err))
      removed
    }
  }

  def status: JsValue = Json.obj(
    "bans"         -> cache.size,
    "last_refresh" -> lastRefresh,
    "last_error"   -> lastError,
    "node"         -> nodeId
  )
}
