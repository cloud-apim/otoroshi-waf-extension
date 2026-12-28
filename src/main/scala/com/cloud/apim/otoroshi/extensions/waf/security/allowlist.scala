package com.cloud.apim.otoroshi.extensions.waf.security

import play.api.Logger
import play.api.libs.json.*

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * One identity the fabric is not allowed to ban.
 *
 * `until` is optional and normally absent: the point of the primitive is the permanent case — the
 * partner whose integration test suite trips every rate limit, the monitoring probe, the office
 * address. A bounded one is still useful ("leave them alone while we tune"), so it is offered, but
 * it is not the default.
 */
final case class AllowlistEntry(
    ref: IdentityRef,
    reason: String,
    addedBy: String,
    addedAt: Long,
    until: Option[Long] = None
) extends SharedEntry {
  def permanent: Boolean           = until.isEmpty
  def decidedAt: Long              = addedAt
  def expired(now: Long): Boolean  = until.exists(_ <= now)
  def json: JsValue = Json.obj(
    "ref"       -> ref.json,
    "key"       -> ref.key,
    "reason"    -> reason,
    "added_by"  -> addedBy,
    "added_at"  -> addedAt,
    "until"     -> until,
    "permanent" -> permanent
  )
}

object AllowlistEntry {
  def read(json: JsValue): Option[AllowlistEntry] = Try {
    AllowlistEntry(
      ref = IdentityRef((json \ "ref" \ "kind").as[String], (json \ "ref" \ "value").as[String]),
      reason = (json \ "reason").asOpt[String].getOrElse(""),
      addedBy = (json \ "added_by").asOpt[String].getOrElse("unknown"),
      addedAt = (json \ "added_at").asOpt[Long].getOrElse(0L),
      until = (json \ "until").asOpt[Long]
    )
  }.toOption
}

/**
 * The identities that can never be banned.
 *
 * It is deliberately **not** the same thing as a threat policy's `exemptions`. Those are address
 * ranges, configured ahead of time, on one policy, by whoever edits the policy. This is an
 * operational register: any kind of identity — apikey, user, fingerprint, address — added in one
 * click during an incident, applying to every route at once.
 *
 * The reason it exists as a store rather than as a UI shortcut for "unban" is the ledger. Unbanning
 * a caller who is still accumulating threat score buys minutes: the next window promotes them
 * again, and the operator who unbanned them looks wrong. So the check lives in [[BanStore.ban]] —
 * the single point every ban goes through, from every module — and the answer is the same whichever
 * path asks.
 *
 * The nodes share it the way they share the bans, see [[SharedRegister]].
 */
class AllowlistStore(hashKey: String, store: SharedStateStore, logger: Logger, maxPending: Int = 10000)(using ec: ExecutionContext)
    extends SharedRegister[AllowlistEntry](hashKey, store, logger, "allowlist", AllowlistEntry.read, maxPending) {

  def all: Seq[AllowlistEntry] = {
    val now = System.currentTimeMillis()
    cache.values.filterNot(_.expired(now)).toSeq.sortBy(-_.addedAt)
  }

  // -----------------------------------------------------------------------------------------------
  // writes
  // -----------------------------------------------------------------------------------------------

  def allow(
      ref: IdentityRef,
      reason: String,
      addedBy: String,
      until: Option[Long] = None
  ): Future[AllowlistEntry] = {
    val entry = AllowlistEntry(ref, reason, addedBy, System.currentTimeMillis(), until)
    decide(ref, new PendingWrite(Some(entry), entry.decidedAt))(share(entry)).map { result =>
      result match {
        case Success(_)   => logger.info(s"allowlisted ${ref.key} — $reason")
        case Failure(err) => logger.error(s"could not share the allowlist entry for ${ref.key}, it stays local to this node until it is", err)
      }
      entry
    }
  }

  /** True once it is shared. When it could not be, the entry is gone on this node alone until it is. */
  def remove(ref: IdentityRef): Future[Boolean] =
    lift(ref).map { result =>
      result.failed.foreach(err => logger.error(s"could not share that ${ref.key} is not on the allowlist any more, it stays local to this node until it is", err))
      result.isSuccess
    }

  def status: JsValue = Json.obj(
    "entries"      -> cache.size,
    "last_refresh" -> lastRefresh,
    "last_error"   -> lastError
  )
}
