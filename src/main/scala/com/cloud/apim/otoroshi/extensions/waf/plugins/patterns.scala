package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins

import com.cloud.apim.otoroshi.extensions.waf.patterns.*
import com.cloud.apim.otoroshi.extensions.waf.security.*
import org.apache.pekko.stream.Materializer
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import play.api.libs.json.*
import play.api.libs.typedmap.TypedKey
import play.api.mvc.Result

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * What the pattern guard does with an attack it detects, and how easily it calls something one
 * (BEH-7, BEH-8).
 *
 * `mode`: `observe` only reports, `review` proposes a rule a person approves, `autonomous` puts it in
 * force at once when it passes stricter bars. `fingerprint_header` names the header a front in this
 * gateway's control sends the TLS fingerprint in (BOT-6): empty, no header is believed.
 */
final case class CloudApimPatternGuardConfig(
    mode: String = "review",
    sensitivity: String = "medium",
    learningHours: Double = 24.0,
    ruleTtlMinutes: Int = 60,
    ruleWeight: Int = 80,
    maxCollateralPercent: Double = 0.1,
    minRequests: Long = 0L,
    minSources: Long = 10L,
    fingerprintHeader: Option[String] = None,
    advisor: Option[String] = None
) extends NgPluginConfig {

  override def json: JsValue = CloudApimPatternGuardConfig.format.writes(this)

  /** What the analysis is told, which counts in windows rather than hours. */
  def settings(windowMillis: Long): PatternSettings = {
    val base = CloudApimPatternGuardConfig.detectorOf(sensitivity)
    PatternSettings(
      mode = mode,
      detector = base.copy(
        minRequests = if (minRequests > 0L) minRequests else base.minRequests,
        minSources = minSources,
        maxCollateral = maxCollateralPercent / 100.0,
        learningWindows = math.max(1, math.ceil(learningHours * 3600000.0 / windowMillis).toInt)
      ),
      ruleTtlSeconds = ruleTtlMinutes * 60L,
      ruleWeight = ruleWeight,
      advisor = advisor
    )
  }
}

object CloudApimPatternGuardConfig {

  val default: CloudApimPatternGuardConfig = CloudApimPatternGuardConfig()

  val sensitivities: Set[String] = Set("low", "medium", "high")

  def detectorOf(sensitivity: String): DetectorSettings = sensitivity match {
    case "low"  => DetectorSettings(minRequests = 1000L, surgeFactor = 8.0, minScore = 80)
    case "high" => DetectorSettings(minRequests = 100L, surgeFactor = 3.0, minScore = 50)
    case _      => DetectorSettings()
  }

  def modeOf(value: Option[String]): String =
    value.map(_.trim.toLowerCase).filter(PatternSettings.modes.contains).getOrElse(default.mode)

  def sensitivityOf(value: Option[String]): String =
    value.map(_.trim.toLowerCase).filter(sensitivities.contains).getOrElse(default.sensitivity)

  val format: Format[CloudApimPatternGuardConfig] = new Format[CloudApimPatternGuardConfig] {
    override def writes(o: CloudApimPatternGuardConfig): JsValue = Json.obj(
      "mode"                   -> o.mode,
      "sensitivity"            -> o.sensitivity,
      "learning_hours"         -> o.learningHours,
      "rule_ttl_minutes"       -> o.ruleTtlMinutes,
      "rule_weight"            -> o.ruleWeight,
      "max_collateral_percent" -> o.maxCollateralPercent,
      "min_requests"           -> o.minRequests,
      "min_sources"            -> o.minSources,
      "fingerprint_header"     -> o.fingerprintHeader,
      "advisor"                -> o.advisor
    )
    override def reads(json: JsValue): JsResult[CloudApimPatternGuardConfig] = Try {
      val d = CloudApimPatternGuardConfig.default
      CloudApimPatternGuardConfig(
        mode = modeOf(json.select("mode").asOpt[String]),
        sensitivity = sensitivityOf(json.select("sensitivity").asOpt[String]),
        learningHours = json.select("learning_hours").asOpt[Double].filter(_ >= 0.0).getOrElse(d.learningHours),
        ruleTtlMinutes = json.select("rule_ttl_minutes").asOpt[Int].filter(m => m > 0 && m <= PatternEngine.MaxTtlSeconds / 60L).getOrElse(d.ruleTtlMinutes),
        ruleWeight = json.select("rule_weight").asOpt[Int].filter(w => w >= 0 && w <= 100).getOrElse(d.ruleWeight),
        maxCollateralPercent = json.select("max_collateral_percent").asOpt[Double].filter(p => p >= 0.0 && p <= 10.0).getOrElse(d.maxCollateralPercent),
        minRequests = json.select("min_requests").asOpt[Long].filter(_ >= 0L).getOrElse(d.minRequests),
        minSources = json.select("min_sources").asOpt[Long].filter(_ >= 2L).getOrElse(d.minSources),
        fingerprintHeader = json.select("fingerprint_header").asOpt[String].map(_.trim).filter(_.nonEmpty),
        advisor = json.select("advisor").asOpt[String].map(_.trim).filter(_.nonEmpty)
      )
    } match {
      case Success(value) => JsSuccess(value)
      case Failure(err)   => JsError(err.getMessage)
    }
  }

  val configFlow: Seq[String] = Seq(
    "mode", "sensitivity", "rule_ttl_minutes", "rule_weight", "advisor", "fingerprint_header",
    "learning_hours", "max_collateral_percent", "min_requests", "min_sources"
  )

  private def number(label: String, help: String) = Json.obj("type" -> "number", "label" -> label, "props" -> Json.obj("help" -> help))
  private def options(values: (String, String)*)  = JsArray(values.map { case (label, value) => Json.obj("label" -> label, "value" -> value) })

  val configSchema: JsObject = Json.obj(
    "mode"                   -> Json.obj(
      "type"  -> "select",
      "label" -> "Mode",
      "props" -> Json.obj(
        "help"    -> "Only report an attack, propose a rule a person approves, or put the rule in force at once when it passes stricter bars",
        "options" -> options("Observe" -> "observe", "Review" -> "review", "Autonomous" -> "autonomous")
      )
    ),
    "sensitivity"            -> Json.obj(
      "type"  -> "select",
      "label" -> "Sensitivity",
      "props" -> Json.obj(
        "help"    -> "How far from usual traffic, and how many reasons, it takes to call it an attack",
        "options" -> options("Low" -> "low", "Medium" -> "medium", "High" -> "high")
      )
    ),
    "rule_ttl_minutes"       -> number("Rule duration", "Minutes a rule stays in force before it expires by itself, a week at most"),
    "rule_weight"            -> number("Rule weight", "What matching a rule in force contributes to the threat score, for the threat policy to act on"),
    "advisor"                -> Json.obj(
      "type"  -> "select",
      "label" -> "Threat advisor",
      "props" -> Json.obj(
        "help"               -> "A decision model or an LLM asked for its opinion on what is detected. Empty means none is asked",
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/threat-advisors",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "fingerprint_header"     -> Json.obj(
      "type"  -> "string",
      "label" -> "TLS fingerprint header",
      "props" -> Json.obj(
        "help" -> "The header your CDN or load balancer sends the JA3 or JA4 in. Leave empty unless it removes the one a client sends: otherwise anyone can forge it"
      )
    ),
    "learning_hours"         -> number("Learning", "Hours of traffic a route must have seen before anything is called an attack on it"),
    "max_collateral_percent" -> number("Tolerated collateral", "Percentage of the past week's traffic a rule may have touched to be proposed. A fifth of it in autonomous mode"),
    "min_requests"           -> number("Requests floor", "Requests in a window below which a pattern is never an attack. 0 follows the sensitivity"),
    "min_sources"            -> number("Sources floor", "Distinct addresses below which a pattern is never an attack: one address is what the traffic guard and the bans are for")
  )
}

object CloudApimPatternGuard {
  val CellKey: TypedKey[PatternCell] = TypedKey[PatternCell]("cloud-apim.waf.patterns.cell")
}

/**
 * Sees an attack spread over many addresses by what its requests have in common (BEH-7), and applies
 * the temporary rules made against it (BEH-8).
 *
 * On the request it does two things, both in memory: count it, and check it against the rules in force
 * on the route. A match is a signal on the threat bus and nothing else, so the threat policy decides
 * what it does. Everything that takes time, comparing with the past, building a rule, replaying it,
 * asking an advisor, is done elsewhere by the [[PatternEngine]].
 *
 * It runs after the bot guard, which tells it who is a verified bot, and before what may refuse the
 * request, which must be counted all the same.
 */
class CloudApimPatternGuard extends NgAccessValidator with NgRequestTransformer {

  override def steps: Seq[NgStep]                          = Seq(NgStep.ValidateAccess, NgStep.TransformResponse)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.AccessControl, CloudApimSecuritySuite.category)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = false
  override def core: Boolean                               = true
  override def name: String                                = "Cloud APIM Threat Protection - Pattern guard"
  override def description: Option[String]                 =
    "Detects an attack spread over many addresses by what its requests have in common, and applies temporary rules against it".some
  override def defaultConfigObject: Option[NgPluginConfig] = CloudApimPatternGuardConfig.default.some

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = CloudApimPatternGuardConfig.configFlow
  override def configSchema: Option[JsObject] = CloudApimPatternGuardConfig.configSchema.some

  override def isTransformRequestAsync: Boolean  = false
  override def isTransformResponseAsync: Boolean = true
  override def transformsRequest: Boolean        = false
  override def transformsResponse: Boolean       = true
  override def transformsError: Boolean          = false

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    ThreatSupport.module.foreach { mod =>
      val config   = ctx.cachedConfig(internalName)(CloudApimPatternGuardConfig.format).getOrElse(CloudApimPatternGuardConfig.default)
      val identity = ThreatSupport.identityOf(ctx.request, ctx.attrs)
      if (mod.allowlist.check(identity).isEmpty) {
        val now     = System.currentTimeMillis()
        val network = env.adminExtensions.extension[CloudApimWafExtension].flatMap(e => Try(e.reputation.network(identity.ip)).toOption.flatten)
        val key     = PatternKeys.of(
          method = ctx.request.method,
          rawPath = ctx.request.thePath,
          userAgent = ctx.request.headers.get("User-Agent"),
          network = network.map(n => s"AS${n.asn}"),
          tls = config.fingerprintHeader.flatMap(ctx.request.headers.get),
          tlsExpected = config.fingerprintHeader.isDefined
        )
        val bot     = ctx.attrs.get(ThreatKeys.VerifiedBotKey).isDefined
        val cell    = mod.patterns.collector.observe(
          routeId = ctx.route.id,
          routeName = ctx.route.name,
          settings = config.settings(mod.patterns.settings.windowMillis).json,
          key = key,
          networkName = network.map(_.org).filter(_.nonEmpty),
          ip = identity.ip,
          target = ctx.request.theUrl,
          verifiedBot = bot,
          now = now
        )
        ctx.attrs.put(CloudApimPatternGuard.CellKey -> cell)
        if (!bot) mod.patterns.matching(ctx.route.id, key, now).foreach { rule =>
          ThreatBus.contribute(
            ctx.attrs,
            identity,
            ThreatSignal(
              source = ThreatSignal.PatternSource,
              kind = "pattern",
              weight = rule.detection.settings.ruleWeight,
              tag = "patterns:rule",
              detail = Some(s"matches a temporary rule against ${rule.detection.rule.map(_.pattern.label).getOrElse(rule.detection.label)} (${rule.id})")
            )
          )
        }
      }
    }
    NgAccess.NgAllowed.vfuture
  }

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    ctx.attrs.get(CloudApimPatternGuard.CellKey).foreach(_.answer(ctx.rawResponse.status))
    ctx.otoroshiResponse.rightf
  }
}
