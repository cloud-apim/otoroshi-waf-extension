package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins

import com.cloud.apim.otoroshi.extensions.waf.challenge.{Interstitial, Pow}
import com.cloud.apim.otoroshi.extensions.waf.entities.ChallengeProvider
import com.cloud.apim.otoroshi.extensions.waf.security.*
import org.apache.pekko.stream.Materializer
import otoroshi.env.Env
import otoroshi.gateway.Errors
import otoroshi.next.plugins.api.*
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import play.api.libs.json.*
import play.api.mvc.{Cookie, RequestHeader, Result, Results}

import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}

final case class CloudApimThreatConfig(policy: Option[String] = None) extends NgPluginConfig {
  override def json: JsValue = CloudApimThreatConfig.format.writes(this)
}

object CloudApimThreatConfig {

  val default: CloudApimThreatConfig = CloudApimThreatConfig()

  val format: Format[CloudApimThreatConfig] = new Format[CloudApimThreatConfig] {
    override def writes(o: CloudApimThreatConfig): JsValue = Json.obj("policy" -> o.policy)
    override def reads(json: JsValue): JsResult[CloudApimThreatConfig] = Try {
      CloudApimThreatConfig(policy = json.select("policy").asOpt[String].map(_.trim).filter(_.nonEmpty))
    } match {
      case Success(value) => JsSuccess(value)
      case Failure(err)   => JsError(err.getMessage)
    }
  }

  val configFlow: Seq[String] = Seq("policy")

  val configSchema: JsObject = Json.obj(
    "policy" -> Json.obj(
      "type"  -> "select",
      "label" -> "Threat policy",
      "props" -> Json.obj(
        "help"               -> "Leave empty to run against a built-in dry-run policy that records but never enforces",
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/threat-policies",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    )
  )
}

private[plugins] object ThreatSupport {

  def module(using env: Env): Option[SecurityModule] =
    env.adminExtensions.extension[CloudApimWafExtension].map(_.security)

  def identityOf(request: RequestHeader, attrs: TypedMap)(using env: Env): ClientIdentity =
    ClientIdentity.from(request, attrs)

  /** Delays without holding a thread, so a tarpit costs the attacker a connection and us nothing. */
  def delay[A](duration: FiniteDuration, value: => A)(using env: Env, ec: ExecutionContext): Future[A] = {
    if (duration.toMillis <= 0L) Future.successful(value)
    else {
      val promise = Promise[A]()
      env.otoroshiScheduler.scheduleOnce(duration)(promise.trySuccess(value))
      promise.future
    }
  }

  /**
   * `value` once `duration` has passed, the request held in `slot` until then (BEH-5).
   *
   * Nothing waits on a thread: the scheduler completes it. The slot is given back when the hold is
   * over, whatever happens next.
   */
  def holdThen[A](slot: TarpitSlot, duration: FiniteDuration)(value: => Future[A])(using env: Env, ec: ExecutionContext): Future[A] =
    delay(duration, ()).flatMap { _ =>
      slot.release()
      value
    }.andThen { case _ => slot.release() }

  def deny(status: Int, ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[Result] =
    Errors.craftResponseResult(
      message = "",
      status = Results.Status(status),
      req = ctx.request,
      maybeDescriptor = None,
      maybeCauseId = None,
      duration = ctx.report.getDurationNow(),
      overhead = ctx.report.getOverheadInNow(),
      attrs = ctx.attrs,
      maybeRoute = ctx.route.some,
      emptyBody = true
    )

  def denyT(status: Int, ctx: NgTransformerRequestContext)(using env: Env, ec: ExecutionContext): Future[Result] =
    Errors.craftResponseResult(
      message = "",
      status = Results.Status(status),
      req = ctx.request,
      maybeDescriptor = None,
      maybeCauseId = None,
      duration = ctx.report.getDurationNow(),
      overhead = ctx.report.getOverheadInNow(),
      attrs = ctx.attrs,
      maybeRoute = ctx.route.some,
      emptyBody = true
    )
}

/**
 * Refuses callers who are already banned, as early as the gateway allows.
 *
 * Deliberately separate from the response engine: a ban is a decision that was already taken, so
 * enforcing it should not wait for the rule engine to inspect a request nobody is going to serve.
 * The lookup is a node-local map read — no I/O, whatever the size of the ban list.
 */
class CloudApimThreatGate extends NgAccessValidator {

  override def steps: Seq[NgStep]                          = Seq(NgStep.ValidateAccess)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.AccessControl, CloudApimSecuritySuite.category)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = false
  override def core: Boolean                               = true
  override def name: String                                = "Cloud APIM Threat Protection - Threat gate"
  override def description: Option[String]                 =
    "Refuses callers that are already banned, before any inspection happens".some
  override def defaultConfigObject: Option[NgPluginConfig] = CloudApimThreatConfig.default.some

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = CloudApimThreatConfig.configFlow
  override def configSchema: Option[JsObject] = CloudApimThreatConfig.configSchema.some

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = ctx.cachedConfig(internalName)(CloudApimThreatConfig.format).getOrElse(CloudApimThreatConfig.default)
    ThreatSupport.module match {
      case None      => NgAccess.NgAllowed.vfuture
      case Some(mod) =>
        val identity = ThreatSupport.identityOf(ctx.request, ctx.attrs)
        val policy   = mod.policyOrDefault(config.policy)
        ThreatBus.start(ctx.attrs, identity)
        // the allowlist already stops bans being *issued*; checking it here closes the window where
        // a ban issued a moment earlier is still in this node's cache waiting for the next refresh
        if (policy.isExempt(identity.ip) || mod.allowlist.check(identity).isDefined) {
          NgAccess.NgAllowed.vfuture
        } else {
          mod.bans.check(identity) match {
            case None      => NgAccess.NgAllowed.vfuture
            case Some(ban) =>
              // the caller this is most meant for: already judged, and back
              val slot     = if (!policy.dryRun && policy.slowRefusalMillis > 0L) mod.tarpit.acquire() else None
              val decision = ThreatDecision(
                action = ThreatAction.Ban,
                score = ban.score,
                tier = None,
                dryRun = policy.dryRun,
                reason = s"already banned: ${ban.reason}",
                heldMillis = slot.map(_ => policy.slowRefusalMillis).getOrElse(0L)
              )
              ctx.attrs.put(ThreatKeys.DecisionKey -> decision)
              mod.record(
                category = "ban",
                identity = identity,
                decision = decision,
                tags = ban.tags,
                signals = ban.signals,
                routeId = ctx.route.id.some,
                routeName = ctx.route.name.some,
                message = s"${ban.ref.key} is banned until ${ban.until}"
              )
              if (decision.enforced) {
                def refuse = ThreatSupport.deny(403, ctx).map(NgAccess.NgDenied.apply)
                slot.fold(refuse)(ThreatSupport.holdThen(_, policy.slowRefusal)(refuse))
              } else NgAccess.NgAllowed.vfuture
          }
        }
    }
  }
}

/**
 * Turns the accumulated threat score into one graded action.
 *
 * Runs as a request transformer so it sits **after** the detectors: reputation contributes during
 * access validation, and the WAF during request transformation. Place it last in the chain.
 */
class CloudApimThreatResponse extends NgRequestTransformer {

  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.AccessControl, CloudApimSecuritySuite.category)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = false
  override def core: Boolean                               = true
  override def name: String                                = "Cloud APIM Threat Protection - Threat response"
  override def description: Option[String]                 =
    "Reads the accumulated threat score and applies one graded action: log, challenge, throttle, tarpit, deny or ban".some
  override def defaultConfigObject: Option[NgPluginConfig] = CloudApimThreatConfig.default.some

  override def isTransformRequestAsync: Boolean = true
  override def transformsRequest: Boolean       = true
  override def transformsResponse: Boolean      = false
  override def transformsError: Boolean         = false

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = CloudApimThreatConfig.configFlow
  override def configSchema: Option[JsObject] = CloudApimThreatConfig.configSchema.some

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx.cachedConfig(internalName)(CloudApimThreatConfig.format).getOrElse(CloudApimThreatConfig.default)
    ThreatSupport.module match {
      case None      => ctx.otoroshiRequest.rightf
      case Some(mod) =>
        // a challenge answer comes back as a post to the very same url, so it is picked up before
        // anything else — the caller is mid-verification, not making a fresh request
        ctx.request.headers.get(Interstitial.submissionHeader) match {
          case Some(raw) => handleSubmission(mod, ctx, config, raw)
          case None      => evaluate(mod, ctx, config)
        }
    }
  }

  private def evaluate(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      config: CloudApimThreatConfig
  )(using env: Env, ec: ExecutionContext): Future[Either[Result, NgPluginHttpRequest]] = {
    // the gate already acted on this request; acting twice would double-count and double-log
    if (ctx.attrs.get(ThreatKeys.DecisionKey).isDefined) {
      ctx.otoroshiRequest.rightf
    } else {
      // richer than at access time: the apikey plugin has run by now
      val identity = ThreatSupport.identityOf(ctx.request, ctx.attrs)
      val policy   = mod.policyOrDefault(config.policy)
      if (policy.isExempt(identity.ip)) {
        ctx.otoroshiRequest.rightf
      } else {
        val score = ThreatBus.start(ctx.attrs, identity)
        // the policy weighs the WAF verdicts and may take a block as decisive, so the number that
        // drives the tier is the policy's, not the raw sum of emitted weights
        val effective = policy.effectiveScore(score)
        val decisive  = policy.isDecisiveBlock(score)
        policy.tierFor(effective) match {
          case None if score.isEmpty => ctx.otoroshiRequest.rightf
          case None                  =>
            // below every tier: still worth recording, that is what tuning reads
            record(
              mod, ctx, identity, score,
              ThreatDecision(ThreatAction.Allow, effective, None, policy.dryRun, "below every tier"),
              policy
            )
            ctx.otoroshiRequest.rightf
          case Some((index, tier))   =>
            val decision = ThreatDecision(
              action = tier.resolvedAction,
              score = effective,
              tier = Some(index),
              dryRun = policy.dryRun,
              reason =
                if (decisive) s"WAF block decisive → tier ${tier.minScore} (${tier.action})"
                else s"score $effective reached tier ${tier.minScore} (${tier.action})"
            )
            ctx.attrs.put(ThreatKeys.DecisionKey -> decision)
            apply(mod, ctx, identity, score, decision, tier, policy)
        }
      }
    }
  }

  /**
   * Verifies a challenge answer and grants clearance.
   *
   * Answers with 204 and the cookie: the interstitial reloads, and the reloaded request carries the
   * cookie and sails through. A failed answer is refused rather than retried silently, so a broken
   * or hostile solver cannot spin here for free.
   */
  private def handleSubmission(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      config: CloudApimThreatConfig,
      raw: String
  )(using env: Env, ec: ExecutionContext): Future[Either[Result, NgPluginHttpRequest]] = {
    val policy   = mod.policyOrDefault(config.policy)
    val identity = ThreatSupport.identityOf(ctx.request, ctx.attrs)
    val ua       = ctx.request.headers.get("User-Agent")
    mod.challengeProvider(policy.challengeProvider) match {
      case None           => ThreatSupport.denyT(403, ctx).map(Left.apply)
      case Some(provider) =>
        val submission = Try(Json.parse(raw)).getOrElse(Json.obj())
        mod.challenges.verify(provider, submission, Some(identity.ip), ua).map {
          case Left(reason)     =>
            mod.record(
              category = "challenge",
              identity = identity,
              decision = ThreatDecision(ThreatAction.Deny, 0, None, policy.dryRun, s"challenge failed: $reason"),
              tags = Seq("challenge:failed"),
              signals = JsArray(Seq.empty),
              routeId = ctx.route.id.some,
              routeName = ctx.route.name.some,
              message = s"challenge answer refused: $reason"
            )
            Left(Results.Forbidden(""))
          case Right(clearance) =>
            mod.record(
              category = "challenge",
              identity = identity,
              decision = ThreatDecision(ThreatAction.Allow, clearance.score, None, policy.dryRun, "challenge passed"),
              tags = Seq("challenge:passed"),
              signals = JsArray(Seq.empty),
              routeId = ctx.route.id.some,
              routeName = ctx.route.name.some,
              message = "challenge passed, clearance granted"
            )
            Left(
              Results.NoContent.withCookies(
                Cookie(
                  name = provider.cookieName,
                  value = Pow.signClearance(clearance, mod.challengeSecret(provider)),
                  maxAge = Some(provider.clearanceTtl.toSeconds.toInt),
                  path = "/",
                  secure = ctx.request.theSecured,
                  httpOnly = true,
                  sameSite = Some(Cookie.SameSite.Lax)
                )
              )
            )
        }
    }
  }

  /** True when this caller already holds valid clearance, so the tier is satisfied. */
  private def hasClearance(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      provider: ChallengeProvider,
      identity: ClientIdentity
  )(using env: Env): Boolean = {
    ctx.request.cookies
      .get(provider.cookieName)
      .flatMap { cookie =>
        Pow.verifyClearance(
          cookie.value,
          provider.id,
          mod.challengeSecret(provider),
          Some(identity.ip),
          ctx.request.headers.get("User-Agent")
        )
      }
      .isDefined
  }

  private def record(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      identity: ClientIdentity,
      score: ThreatScore,
      decision: ThreatDecision,
      policy: ThreatPolicy
  ): Unit = {
    mod.record(
      category = "threat",
      identity = identity,
      decision = decision,
      tags = score.tags,
      signals = JsArray(score.signals.map(_.json)),
      routeId = ctx.route.id.some,
      routeName = ctx.route.name.some,
      message = decision.reason,
      // only enforced denials feed the cross-request memory: a dry run must not accumulate towards
      // a ban it was explicitly told not to issue. The ledger charges what the policy judged, not the
      // raw sum, so a re-weighted or decisive WAF block accrues at its decided value. A throttled
      // request is not charged: a whole route's surge throttles everyone, and must never ban them
      ledgerWeight = if (decision.enforced && decision.action.denies) charged(score, decision, policy) else 0
    )
  }

  /**
   * What a refusal adds to the caller's record.
   *
   * A rule against an attack pattern ends by itself or when someone stops it (BEH-8). A ban earned by
   * matching it would outlive it, so its signal is left out of what is charged.
   */
  private def charged(score: ThreatScore, decision: ThreatDecision, policy: ThreatPolicy): Int = {
    val others = score.signals.filterNot(_.source == ThreatSignal.PatternSource)
    if (others.size == score.signals.size) decision.score else policy.effectiveScore(score.copy(signals = others))
  }

  private def apply(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      identity: ClientIdentity,
      score: ThreatScore,
      decision: ThreatDecision,
      tier: ThreatTier,
      policy: ThreatPolicy
  )(using env: Env, ec: ExecutionContext): Future[Either[Result, NgPluginHttpRequest]] = {
    if (decision.action == ThreatAction.Throttle) throttle(mod, ctx, identity, score, decision, tier, policy)
    else holdOrRefuse(mod, ctx, identity, score, decision, tier, policy)
  }

  /**
   * BEH-4: the caller may go on at the tier's quota per window, and is refused with a 429 past it.
   * Counted only while its score holds it here, so once whatever raised it stops, so does this.
   */
  private def throttle(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      identity: ClientIdentity,
      score: ThreatScore,
      decision: ThreatDecision,
      tier: ThreatTier,
      policy: ThreatPolicy
  )(using env: Env, ec: ExecutionContext): Future[Either[Result, NgPluginHttpRequest]] = {
    if (policy.dryRun) {
      record(mod, ctx, identity, score, decision, policy)
      ctx.otoroshiRequest.rightf
    } else {
      val caller = policy.banRef(identity).getOrElse(IdentityRef(IdentityRef.Ip, identity.ip))
      mod.throttles.hit(policy.id, caller, tier.throttleQuota, tier.throttleWindow).transformWith {
        case Success(count) if count.exceeded =>
          record(
            mod, ctx, identity, score,
            decision.copy(
              throttled = true,
              reason = s"${decision.reason}, past ${count.quota} requests in ${tier.throttleWindow.toSeconds}s"
            ),
            policy
          )
          val retryAfter = math.max(1L, (count.retryAfterMillis + 999L) / 1000L)
          ThreatSupport.denyT(429, ctx).map(r => Left(r.withHeaders("Retry-After" -> retryAfter.toString)))
        case _                                =>
          // under the quota, or the shared store unreachable: a throttle is never worth an outage
          record(mod, ctx, identity, score, decision, policy)
          ctx.otoroshiRequest.rightf
      }
    }
  }

  private def holdOrRefuse(
      mod: SecurityModule,
      ctx: NgTransformerRequestContext,
      identity: ClientIdentity,
      score: ThreatScore,
      decision: ThreatDecision,
      tier: ThreatTier,
      policy: ThreatPolicy
  )(using env: Env, ec: ExecutionContext): Future[Either[Result, NgPluginHttpRequest]] = {
    // BEH-5: a tarpit, and a refusal held before it is sent, each take one of this node's slots.
    // With none left they happen at once, and the event says how long the request was really held
    val holdFor: FiniteDuration = decision.action match {
      case ThreatAction.Challenge                => Duration.Zero
      case ThreatAction.Tarpit if !policy.dryRun => tier.tarpit
      case _ if decision.enforced                => policy.slowRefusal
      case _                                     => Duration.Zero
    }
    val slot = if (holdFor.toMillis > 0L) mod.tarpit.acquire() else None
    record(mod, ctx, identity, score, decision.copy(heldMillis = slot.map(_ => holdFor.toMillis).getOrElse(0L)), policy)
    def refuse = ThreatSupport.denyT(tier.status, ctx).map(Left.apply)
    if (decision.action == ThreatAction.Challenge) {
      // a challenge is neither an allow nor a deny: it is a question, and it is skipped entirely
      // when the caller has already answered one recently
      mod.challengeProvider(policy.challengeProvider) match {
        case None                                              => ctx.otoroshiRequest.rightf
        case Some(_) if policy.dryRun                          => ctx.otoroshiRequest.rightf
        case Some(provider) if hasClearance(mod, ctx, provider, identity) => ctx.otoroshiRequest.rightf
        case Some(provider)                                    =>
          mod.challenges.issue(provider, decision.score).map { issued =>
            Left(
              Results
                .Ok(Interstitial.render(provider, issued))
                .as("text/html; charset=utf-8")
                .withHeaders("Cache-Control" -> "no-store")
            )
          }
      }
    } else if (!decision.enforced) {
      // dry run, or a non-denying action: the request goes through either way
      decision.action match {
        case ThreatAction.Tarpit if !policy.dryRun =>
          slot.fold(ctx.otoroshiRequest.rightf)(ThreatSupport.holdThen(_, holdFor)(ctx.otoroshiRequest.rightf))
        case _                                     => ctx.otoroshiRequest.rightf
      }
    } else {
      decision.action match {
        case ThreatAction.Ban =>
          policy.banRef(identity).foreach { ref =>
            mod.bans.ban(
              ref = ref,
              duration = tier.banFor,
              reason = decision.reason,
              tags = score.tags,
              score = decision.score,
              signals = JsArray(score.signals.map(_.json)),
              // the signals say why this request scored; the timeline says what the caller has been
              // doing up to now, and outlives the incident that holds it
              timeline = mod.incidents.byKey(ref.key).toSeq.flatMap(_.timeline)
            )
          }
          slot.fold(refuse)(ThreatSupport.holdThen(_, holdFor)(refuse))
        case _                =>
          slot.fold(refuse)(ThreatSupport.holdThen(_, holdFor)(refuse))
      }
    }
  }
}
