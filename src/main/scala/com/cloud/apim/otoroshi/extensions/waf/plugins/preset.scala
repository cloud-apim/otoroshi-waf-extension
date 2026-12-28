package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins

import com.cloud.apim.otoroshi.extensions.waf.objects.ObjectTemplate
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, PluginIndex}
import otoroshi.next.plugins.api.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.util.{Failure, Success, Try}

final case class CloudApimSecuritySuitePresetConfig(
    threatPolicy: Option[String] = None,
    botPolicy: Option[String] = None,
    wafConfig: Option[String] = None,
    gate: Boolean = true,
    bots: Boolean = true,
    reputation: Boolean = true,
    waf: Boolean = true,
    fail2ban: Boolean = false,
    response: Boolean = true,
    reputationMode: String = "block",
    fail2banDryRun: Boolean = true,
    // DLP-3: off by default, because it rewrites responses rather than refusing requests
    errorLeakage: Boolean = false,
    errorLeakageMode: String = "mask",
    // DLP-1/DLP-2: off by default too, for the same reason. Detectors not named keep their default
    sensitiveData: Boolean = false,
    sensitiveDataMode: String = "enforce",
    sensitiveDataDetectors: Map[String, String] = Map.empty,
    // WAF-4: off by default, a route that takes no upload has nothing to judge
    uploads: Boolean = false,
    uploadsMode: String = "enforce",
    uploadsAllowedExtensions: Seq[String] = Seq.empty,
    // WAF-5: a malware scanner for the uploads, and whether a scan that cannot be made refuses them
    uploadsScanner: Option[String] = None,
    uploadsScanFailureAction: String = "reject",
    // BEH-3: off by default, a route without a login endpoint has nothing for it to count
    login: Boolean = false,
    loginPaths: Seq[String] = Seq.empty,
    // BEH-4: off by default, a baseline needs traffic to learn before it means anything
    traffic: Boolean = false,
    trafficSensitivity: String = "medium",
    // BEH-1, BEH-2: off by default, and only reporting once on: a consumer's pace is learned first
    objects: Boolean = false,
    objectsMode: String = "alert",
    objectsPaths: Seq[String] = Seq.empty,
    objectsBudget: Long = 0L,
    // API-1: off by default, and monitoring once on. Empty contract: each route's metadata names its own
    apiContract: Boolean = false,
    apiContractId: Option[String] = None,
    apiContractMode: String = "monitor",
    // BEH-7, BEH-8: off by default, and proposing once on. It learns a day of traffic before it says anything
    patterns: Boolean = false,
    patternsMode: String = "review",
    patternsSensitivity: String = "medium",
    // BOT-6: only a front in the gateway's control may be named here, a client can send any header
    patternsFingerprintHeader: Option[String] = None,
    // OPS-8: a decision model or an LLM asked for its opinion on what is detected
    patternsAdvisor: Option[String] = None,
    include: Seq[String] = Seq.empty,
    exclude: Seq[String] = Seq.empty
) extends NgPluginConfig {
  override def json: JsValue = CloudApimSecuritySuitePresetConfig.format.writes(this)
}

object CloudApimSecuritySuitePresetConfig {

  val default: CloudApimSecuritySuitePresetConfig = CloudApimSecuritySuitePresetConfig()

  private def refOf(json: JsValue, name: String): Option[String] =
    json.select(name).asOpt[String].map(_.trim).filter(_.nonEmpty)

  val format: Format[CloudApimSecuritySuitePresetConfig] = new Format[CloudApimSecuritySuitePresetConfig] {
    override def writes(o: CloudApimSecuritySuitePresetConfig): JsValue = Json.obj(
      "threat_policy"   -> o.threatPolicy,
      "bot_policy"      -> o.botPolicy,
      "waf_config"      -> o.wafConfig,
      "gate"            -> o.gate,
      "bots"            -> o.bots,
      "reputation"      -> o.reputation,
      "waf"             -> o.waf,
      "fail2ban"        -> o.fail2ban,
      "response"        -> o.response,
      "reputation_mode" -> o.reputationMode,
      "fail2ban_dry_run" -> o.fail2banDryRun,
      "error_leakage"   -> o.errorLeakage,
      "error_leakage_mode" -> o.errorLeakageMode,
      "sensitive_data"  -> o.sensitiveData,
      "sensitive_data_mode" -> o.sensitiveDataMode,
      "sensitive_data_detectors" -> o.sensitiveDataDetectors,
      "uploads"         -> o.uploads,
      "uploads_mode"    -> o.uploadsMode,
      "uploads_allowed_extensions" -> o.uploadsAllowedExtensions,
      "uploads_scanner" -> o.uploadsScanner,
      "uploads_scan_failure_action" -> o.uploadsScanFailureAction,
      "login"           -> o.login,
      "login_paths"     -> o.loginPaths,
      "traffic"         -> o.traffic,
      "traffic_sensitivity" -> o.trafficSensitivity,
      "objects"         -> o.objects,
      "objects_mode"    -> o.objectsMode,
      "objects_paths"   -> o.objectsPaths,
      "objects_budget"  -> o.objectsBudget,
      "api_contract"    -> o.apiContract,
      "api_contract_id" -> o.apiContractId,
      "api_contract_mode" -> o.apiContractMode,
      "patterns"        -> o.patterns,
      "patterns_mode"   -> o.patternsMode,
      "patterns_sensitivity" -> o.patternsSensitivity,
      "patterns_fingerprint_header" -> o.patternsFingerprintHeader,
      "patterns_advisor" -> o.patternsAdvisor,
      "include"         -> o.include,
      "exclude"         -> o.exclude
    )
    override def reads(json: JsValue): JsResult[CloudApimSecuritySuitePresetConfig] = Try {
      CloudApimSecuritySuitePresetConfig(
        threatPolicy = refOf(json, "threat_policy"),
        botPolicy = refOf(json, "bot_policy"),
        wafConfig = refOf(json, "waf_config"),
        gate = json.select("gate").asOpt[Boolean].getOrElse(true),
        bots = json.select("bots").asOpt[Boolean].getOrElse(true),
        reputation = json.select("reputation").asOpt[Boolean].getOrElse(true),
        waf = json.select("waf").asOpt[Boolean].getOrElse(true),
        fail2ban = json.select("fail2ban").asOpt[Boolean].getOrElse(false),
        response = json.select("response").asOpt[Boolean].getOrElse(true),
        reputationMode = json.select("reputation_mode").asOpt[String].getOrElse("block"),
        fail2banDryRun = json.select("fail2ban_dry_run").asOpt[Boolean].getOrElse(true),
        errorLeakage = json.select("error_leakage").asOpt[Boolean].getOrElse(false),
        errorLeakageMode = json.select("error_leakage_mode").asOpt[String].map(_.trim.toLowerCase).filter(Set("mask", "monitor")).getOrElse("mask"),
        sensitiveData = json.select("sensitive_data").asOpt[Boolean].getOrElse(false),
        sensitiveDataMode = CloudApimSensitiveDataConfig.modeOf(json.select("sensitive_data_mode").asOpt[String]),
        sensitiveDataDetectors = CloudApimSensitiveDataConfig.detectorsOf(json.select("sensitive_data_detectors").asOpt[JsObject]),
        uploads = json.select("uploads").asOpt[Boolean].getOrElse(false),
        uploadsMode = CloudApimUploadGuardConfig.modeOf(json.select("uploads_mode").asOpt[String]),
        uploadsAllowedExtensions = json.select("uploads_allowed_extensions").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
        uploadsScanner = refOf(json, "uploads_scanner"),
        uploadsScanFailureAction =
          json.select("uploads_scan_failure_action").asOpt[String].map(_.trim.toLowerCase).filter(Set("reject", "allow")).getOrElse("reject"),
        login = json.select("login").asOpt[Boolean].getOrElse(false),
        loginPaths = json.select("login_paths").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
        traffic = json.select("traffic").asOpt[Boolean].getOrElse(false),
        trafficSensitivity = json.select("traffic_sensitivity").asOpt[String].map(_.trim.toLowerCase).filter(Set("low", "medium", "high")).getOrElse("medium"),
        objects = json.select("objects").asOpt[Boolean].getOrElse(false),
        objectsMode = json.select("objects_mode").asOpt[String].map(_.trim.toLowerCase).filter(Set("alert", "score")).getOrElse("alert"),
        objectsPaths = json.select("objects_paths").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
        objectsBudget = json.select("objects_budget").asOpt[Long].filter(_ >= 0L).getOrElse(0L),
        apiContract = json.select("api_contract").asOpt[Boolean].getOrElse(false),
        apiContractId = json.select("api_contract_id").asOpt[String].map(_.trim).filter(_.nonEmpty),
        apiContractMode = json.select("api_contract_mode").asOpt[String].map(_.trim.toLowerCase).filter(Set("monitor", "enforce")).getOrElse("monitor"),
        patterns = json.select("patterns").asOpt[Boolean].getOrElse(false),
        patternsMode = CloudApimPatternGuardConfig.modeOf(json.select("patterns_mode").asOpt[String]),
        patternsSensitivity = CloudApimPatternGuardConfig.sensitivityOf(json.select("patterns_sensitivity").asOpt[String]),
        patternsFingerprintHeader = refOf(json, "patterns_fingerprint_header"),
        patternsAdvisor = refOf(json, "patterns_advisor"),
        include = json.select("include").asOpt[Seq[String]].getOrElse(Seq.empty).filter(_.trim.nonEmpty),
        exclude = json.select("exclude").asOpt[Seq[String]].getOrElse(Seq.empty).filter(_.trim.nonEmpty)
      )
    } match {
      case Success(value) => JsSuccess(value)
      case Failure(err)   => JsError(err.getMessage)
    }
  }

  val configFlow: Seq[String] = Seq(
    "threat_policy",
    "gate",
    "bots",
    "bot_policy",
    "reputation",
    "reputation_mode",
    "waf",
    "waf_config",
    "fail2ban",
    "fail2ban_dry_run",
    "response",
    "error_leakage",
    "error_leakage_mode",
    "sensitive_data",
    "sensitive_data_mode",
    "sensitive_data_detectors",
    "uploads",
    "uploads_mode",
    "uploads_allowed_extensions",
    "uploads_scanner",
    "uploads_scan_failure_action",
    "login",
    "login_paths",
    "traffic",
    "traffic_sensitivity",
    "objects",
    "objects_mode",
    "objects_paths",
    "objects_budget",
    "api_contract",
    "api_contract_id",
    "api_contract_mode",
    "patterns",
    "patterns_mode",
    "patterns_sensitivity",
    "patterns_fingerprint_header",
    "patterns_advisor",
    "include",
    "exclude"
  )

  val configSchema: JsObject = Json.obj(
    "threat_policy"   -> Json.obj(
      "type"  -> "select",
      "label" -> "Threat policy",
      "props" -> Json.obj(
        "help"               -> "Shared by the gate and the response. Leave empty for the built-in dry-run policy that records but never enforces.",
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/threat-policies",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "gate"            -> Json.obj(
      "type"  -> "bool",
      "label" -> "Threat gate",
      "props" -> Json.obj("help" -> "Refuse callers that are already banned, before anything else runs")
    ),
    "bots"            -> Json.obj(
      "type"  -> "bool",
      "label" -> "Bot guard",
      "props" -> Json.obj("help" -> "Identify crawlers and verify the ones that publish a method")
    ),
    "bot_policy"      -> Json.obj(
      "type"  -> "select",
      "label" -> "Bot policy",
      "props" -> Json.obj(
        "help"               -> "Leave empty to use the first enabled policy",
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/bot-policies",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "reputation"      -> Json.obj(
      "type"  -> "bool",
      "label" -> "IP reputation",
      "props" -> Json.obj("help" -> "Score the caller against every enabled threat feed and CrowdSec bouncer")
    ),
    "reputation_mode" -> Json.obj(
      "type"  -> "select",
      "label" -> "IP reputation mode",
      "props" -> Json.obj(
        "help"    -> "'monitor' scores and reports without ever denying on its own, leaving the decision to the threat response",
        "options" -> Json.arr(
          Json.obj("label" -> "Block", "value"   -> "block"),
          Json.obj("label" -> "Monitor", "value" -> "monitor")
        )
      )
    ),
    "waf"             -> Json.obj(
      "type"  -> "bool",
      "label" -> "WAF",
      "props" -> Json.obj("help" -> "Run the rule engine. Ignored when no WAF config is selected below.")
    ),
    "waf_config"      -> Json.obj(
      "type"  -> "select",
      "label" -> "WAF config.",
      "props" -> Json.obj(
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/waf-configs",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "fail2ban"        -> Json.obj(
      "type"  -> "bool",
      "label" -> "Fail2ban",
      "props" -> Json.obj(
        "help" -> "Ban callers that keep producing failed responses. Off by default: it is the one detector here your own clients can trip."
      )
    ),
    "fail2ban_dry_run" -> Json.obj(
      "type"  -> "bool",
      "label" -> "Fail2ban dry run",
      "props" -> Json.obj(
        "help" -> "Count and report without banning or refusing anyone. Leave it on until the failure statuses have been checked against real traffic."
      )
    ),
    "response"        -> Json.obj(
      "type"  -> "bool",
      "label" -> "Threat response",
      "props" -> Json.obj("help" -> "Read the accumulated score and apply one graded action. Without it nothing enforces the score.")
    ),
    "error_leakage"   -> Json.obj(
      "type"  -> "bool",
      "label" -> "Error leakage guard",
      "props" -> Json.obj("help" -> "Replace stack traces, SQL errors and debug pages in responses with a neutral error")
    ),
    "error_leakage_mode" -> Json.obj(
      "type"  -> "select",
      "label" -> "Error leakage mode",
      "props" -> Json.obj(
        "help"    -> "'monitor' reports a leak and lets the response through as it is",
        "options" -> Json.arr(
          Json.obj("label" -> "Mask", "value"    -> "mask"),
          Json.obj("label" -> "Monitor", "value" -> "monitor")
        )
      )
    ),
    "sensitive_data"  -> Json.obj(
      "type"  -> "bool",
      "label" -> "Sensitive data guard",
      "props" -> Json.obj("help" -> "Mask card numbers, IBANs, national identifiers and secrets in responses, or refuse the response")
    ),
    "sensitive_data_mode" -> Json.obj(
      "type"  -> "select",
      "label" -> "Sensitive data mode",
      "props" -> Json.obj(
        "help"    -> "'monitor' reports what every detector finds and changes nothing",
        "options" -> Json.arr(
          Json.obj("label" -> "Enforce", "value" -> "enforce"),
          Json.obj("label" -> "Monitor", "value" -> "monitor")
        )
      )
    ),
    "sensitive_data_detectors" -> Json.obj(
      "type"  -> "object",
      "label" -> "Sensitive data detectors",
      "props" -> Json.obj(
        "help" -> s"A detector id and its action: off, log, mask or block. Ids: ${com.cloud.apim.otoroshi.extensions.waf.dlp.Detectors.all.map(_.id).mkString(", ")}. A detector not named keeps its default"
      )
    ),
    "uploads"         -> Json.obj(
      "type"  -> "bool",
      "label" -> "Upload guard",
      "props" -> Json.obj("help" -> "Refuse uploaded files by what they are: disguised scripts and executables, polyglots, archive bombs and zip slips")
    ),
    "uploads_mode"    -> Json.obj(
      "type"  -> "select",
      "label" -> "Upload guard mode",
      "props" -> Json.obj(
        "help"    -> "'monitor' reports what would be refused and lets every upload through",
        "options" -> Json.arr(
          Json.obj("label" -> "Enforce", "value" -> "enforce"),
          Json.obj("label" -> "Monitor", "value" -> "monitor")
        )
      )
    ),
    "uploads_allowed_extensions" -> Json.obj(
      "type"  -> "array",
      "label" -> "Allowed upload extensions",
      "props" -> Json.obj("help" -> "When not empty, the only file extensions accepted, without the dot")
    ),
    "uploads_scanner" -> Json.obj(
      "type"  -> "select",
      "label" -> "Upload malware scanner",
      "props" -> Json.obj(
        "help"               -> "Every uploaded file also goes to this antivirus. Empty means no malware scan",
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/malware-scanners",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "uploads_scan_failure_action" -> Json.obj(
      "type"  -> "select",
      "label" -> "When an upload scan fails",
      "props" -> Json.obj(
        "help"    -> "A scanner down, timing out, or a file too large for it: refuse the upload, or let it through unscanned",
        "options" -> Json.arr(Json.obj("label" -> "Reject", "value" -> "reject"), Json.obj("label" -> "Allow", "value" -> "allow"))
      )
    ),
    "login"           -> Json.obj(
      "type"  -> "bool",
      "label" -> "Login guard",
      "props" -> Json.obj("help" -> "Score credential stuffing, password spraying and likely account takeovers on the login endpoints")
    ),
    "login_paths"     -> Json.obj(
      "type"  -> "array",
      "label" -> "Login paths",
      "props" -> Json.obj("help" -> "Exact paths, or prefixes ending in *. Empty means every POST of the routes")
    ),
    "traffic"         -> Json.obj(
      "type"  -> "bool",
      "label" -> "Traffic guard",
      "props" -> Json.obj("help" -> "Learn the routes' usual traffic and score a surge away from it, per route, source, api key and network")
    ),
    "traffic_sensitivity" -> Json.obj(
      "type"  -> "select",
      "label" -> "Traffic sensitivity",
      "props" -> Json.obj(
        "help"    -> "How far from usual traffic a surge starts: 5 times for low, 3 for medium, 2 for high",
        "options" -> Json.arr(
          Json.obj("label" -> "Low", "value" -> "low"),
          Json.obj("label" -> "Medium", "value" -> "medium"),
          Json.obj("label" -> "High", "value" -> "high")
        )
      )
    ),
    "objects"         -> Json.obj(
      "type"  -> "bool",
      "label" -> "Object guard",
      "props" -> Json.obj("help" -> "Watch each consumer's objects for enumeration and walks through identifiers, and budget the distinct objects it reads")
    ),
    "objects_mode"    -> Json.obj(
      "type"  -> "select",
      "label" -> "Object guard mode",
      "props" -> Json.obj(
        "help"    -> "Only report what is seen, or score it on the threat bus as well",
        "options" -> Json.arr(Json.obj("label" -> "Alert only", "value" -> "alert"), Json.obj("label" -> "Score", "value" -> "score"))
      )
    ),
    "objects_paths"   -> Json.obj(
      "type"  -> "array",
      "label" -> "Object paths",
      "props" -> Json.obj("help" -> "Templates such as /api/orders/{id}. Empty means any path segment shaped like an identifier")
    ),
    "objects_budget"  -> Json.obj(
      "type"  -> "number",
      "label" -> "Object budget",
      "props" -> Json.obj("help" -> "Distinct objects of one kind a consumer may read per hour, across the cluster, refused past it. 0 is none")
    ),
    "api_contract"    -> Json.obj(
      "type"  -> "bool",
      "label" -> "API contract",
      "props" -> Json.obj("help" -> "Check every request against an OpenAPI contract: paths, methods, parameters and bodies")
    ),
    "api_contract_id" -> Json.obj(
      "type"  -> "select",
      "label" -> "Contract",
      "props" -> Json.obj(
        "help"               -> "Empty: each route's metadata names its own, under cloud-apim-api-contract",
        "optionsFrom"        -> "/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1/api-contracts",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "api_contract_mode" -> Json.obj(
      "type"  -> "select",
      "label" -> "Contract mode",
      "props" -> Json.obj(
        "help"    -> "Report what does not match the contract, or refuse it",
        "options" -> Json.arr(Json.obj("label" -> "Monitor", "value" -> "monitor"), Json.obj("label" -> "Enforce", "value" -> "enforce"))
      )
    ),
    "patterns"        -> Json.obj(
      "type"  -> "bool",
      "label" -> "Pattern guard",
      "props" -> Json.obj(
        "help" -> "Detect an attack spread over many addresses by what its requests have in common, and propose a temporary rule against it"
      )
    ),
    "patterns_mode"   -> (CloudApimPatternGuardConfig.configSchema("mode").as[JsObject] ++ Json.obj("label" -> "Pattern guard mode")),
    "patterns_sensitivity" -> (CloudApimPatternGuardConfig.configSchema("sensitivity").as[JsObject] ++ Json.obj("label" -> "Pattern sensitivity")),
    "patterns_fingerprint_header" -> CloudApimPatternGuardConfig.configSchema("fingerprint_header"),
    "patterns_advisor" -> CloudApimPatternGuardConfig.configSchema("advisor"),
    "include"         -> Json.obj(
      "type"  -> "array",
      "label" -> "Apply on paths",
      "props" -> Json.obj(
        "help" -> "Set the scope here, not on the plugin slot: Otoroshi drops a preset's own include/exclude when it expands."
      )
    ),
    "exclude"         -> Json.obj(
      "type"  -> "array",
      "label" -> "Except paths",
      "props" -> Json.obj("help" -> "Same remark as above")
    )
  )
}

/**
 * Lays down the whole detection fabric on a route, in the one order that makes it work.
 *
 * The fabric is a chain of plugins that talk to each other through a shared score, and the chain
 * only means anything if the response runs last: put it before the WAF and it reads a score the WAF
 * has not contributed to yet, silently, with every request still flowing. Composing the five slots
 * by hand is therefore a correctness problem, not a convenience one — this preset expands into them
 * with explicit `plugin_index` values, so the order stops being something a reader has to know.
 *
 * A section switched off expands into nothing at all, rather than into a disabled instance: a
 * plugin that is present but inert is exactly the kind of thing one finds six months later while
 * wondering why it never fired.
 *
 * Not covered, and deliberately: the honeypot and the incoming-request-validator variants of the
 * WAF and of IP reputation. Those run before routing, off the global config, so no route-level
 * preset can reach them.
 */
class CloudApimSecuritySuitePreset extends NgPresetPlugin {

  override def steps: Seq[NgStep]                          =
    Seq(NgStep.ValidateAccess, NgStep.TransformRequest, NgStep.TransformResponse)
  override def categories: Seq[NgPluginCategory]           =
    Seq(NgPluginCategory.AccessControl, CloudApimSecuritySuite.category)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = false
  override def core: Boolean                               = true
  override def name: String                                = "Cloud APIM Threat Protection - Preset"
  override def description: Option[String]                 =
    "Expands into the whole detection fabric — threat gate, bot guard, pattern guard, IP reputation, traffic guard, API contract, WAF, upload guard, login guard, object guard, threat response, error leakage guard and sensitive data guard — in the right order".some
  override def defaultConfigObject: Option[NgPluginConfig] = CloudApimSecuritySuitePresetConfig.default.some

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = CloudApimSecuritySuitePresetConfig.configFlow
  override def configSchema: Option[JsObject] = CloudApimSecuritySuitePresetConfig.configSchema.some

  private def slot(
      plugin: String,
      config: JsObject,
      index: PluginIndex,
      preset: CloudApimSecuritySuitePresetConfig
  ): NgPluginInstance = NgPluginInstance(
    plugin = plugin,
    include = preset.include,
    exclude = preset.exclude,
    config = NgPluginInstanceConfig(config),
    pluginIndex = index.some
  )

  override def expand(ctx: NgPresetPluginContext): Seq[NgPluginInstance] = instances(
    CloudApimSecuritySuitePresetConfig.format
      .reads(ctx.config)
      .getOrElse(CloudApimSecuritySuitePresetConfig.default)
  )

  /** The expansion itself, kept clear of the request context so the resulting chain can be asserted on. */
  def instances(config: CloudApimSecuritySuitePresetConfig): Seq[NgPluginInstance] = {
    val threat = CloudApimThreatConfig(policy = config.threatPolicy).json.asObject

    val gate = Option.when(config.gate) {
      slot(
        NgPluginHelper.pluginId[CloudApimThreatGate],
        threat,
        PluginIndex(validateAccess = 1.0.some),
        config
      )
    }

    val bots = Option.when(config.bots) {
      slot(
        NgPluginHelper.pluginId[CloudApimBotGuard],
        CloudApimBotConfig(policy = config.botPolicy).json.asObject,
        PluginIndex(validateAccess = 2.0.some),
        config
      )
    }

    // after the bot guard, which tells it who is a verified bot, and before what may refuse the request:
    // a refused one is counted too. On the way back it only reads the status, whoever rewrites the body
    val patterns = Option.when(config.patterns) {
      slot(
        NgPluginHelper.pluginId[CloudApimPatternGuard],
        CloudApimPatternGuardConfig(
          mode = config.patternsMode,
          sensitivity = config.patternsSensitivity,
          fingerprintHeader = config.patternsFingerprintHeader,
          advisor = config.patternsAdvisor
        ).json.asObject,
        PluginIndex(validateAccess = 2.5.some, transformResponse = 5.0.some),
        config
      )
    }

    val reputation = Option.when(config.reputation) {
      slot(
        NgPluginHelper.pluginId[CloudApimIpReputation],
        CloudApimIpReputationConfig(mode = config.reputationMode).json.asObject,
        PluginIndex(validateAccess = 3.0.some),
        config
      )
    }

    // the rule engine holds its own config entity, so an unset ref is not a WAF with defaults —
    // it is a WAF with nothing to run
    val waf = config.wafConfig.filter(_ => config.waf).map { ref =>
      slot(
        NgPluginHelper.pluginId[CloudApimWaf],
        CloudApimWafConfigRef(ref = ref).json.asObject,
        PluginIndex(transformRequest = 1.0.some),
        config
      )
    }

    // its own bans are enforced by the gate above; this slot is what counts the failures
    val fail2ban = Option.when(config.fail2ban) {
      slot(
        NgPluginHelper.pluginId[CloudApimFail2Ban],
        CloudApimFail2BanConfig(dryRun = config.fail2banDryRun).json.asObject,
        PluginIndex(validateAccess = 4.0.some),
        config
      )
    }

    // with the access validators, before anything reads a body: a flood is seen at its cheapest
    val traffic = Option.when(config.traffic) {
      slot(
        NgPluginHelper.pluginId[CloudApimTrafficGuard],
        CloudApimTrafficGuardConfig(surgeFactor = CloudApimTrafficGuardConfig.surgeFactorOf(config.trafficSensitivity)).json.asObject,
        PluginIndex(validateAccess = 5.0.some),
        config
      )
    }

    // after the WAF, which reads the form fields, and before the response, which reads what it found
    val uploads = Option.when(config.uploads) {
      slot(
        NgPluginHelper.pluginId[CloudApimUploadGuard],
        CloudApimUploadGuardConfig(
          mode = config.uploadsMode,
          allowedExtensions = config.uploadsAllowedExtensions,
          scanner = config.uploadsScanner,
          scanFailureAction = config.uploadsScanFailureAction
        ).json.asObject,
        PluginIndex(transformRequest = 2.0.some),
        config
      )
    }

    // before the WAF: what does not match the contract never reaches the rule engine. On the way
    // back, before the guards that rewrite a response, so it checks what the backend answered
    val contract = Option.when(config.apiContract) {
      slot(
        NgPluginHelper.pluginId[CloudApimApiContract],
        CloudApimApiContractConfig(contract = config.apiContractId, mode = config.apiContractMode).json.asObject,
        PluginIndex(transformRequest = 0.5.some, transformResponse = 0.5.some),
        config
      )
    }

    // after the uploads, and before the response, which reads what it contributes
    val login = Option.when(config.login) {
      slot(
        NgPluginHelper.pluginId[CloudApimLoginGuard],
        CloudApimLoginGuardConfig(loginPaths = config.loginPaths).json.asObject,
        PluginIndex(transformRequest = 3.0.some, transformResponse = 3.0.some),
        config
      )
    }

    // after the login guard, and before the response, which reads what it contributes. On the way
    // back it only reads the status
    val objects = Option.when(config.objects) {
      slot(
        NgPluginHelper.pluginId[CloudApimObjectGuard],
        CloudApimObjectGuardConfig(
          paths = config.objectsPaths.map(ObjectTemplate(_)),
          autoDetect = config.objectsPaths.isEmpty,
          contribute = config.objectsMode == "score",
          budget = config.objectsBudget
        ).json.asObject,
        PluginIndex(transformRequest = 4.0.some, transformResponse = 4.0.some),
        config
      )
    }

    // far to the right of anything that could still contribute a signal
    val response = Option.when(config.response) {
      slot(
        NgPluginHelper.pluginId[CloudApimThreatResponse],
        threat,
        PluginIndex(transformRequest = 900.0.some),
        config
      )
    }

    // on the way back, first between the backend's errors and the caller
    val leakage = Option.when(config.errorLeakage) {
      slot(
        NgPluginHelper.pluginId[CloudApimErrorLeakageGuard],
        CloudApimErrorLeakageConfig(mode = config.errorLeakageMode).json.asObject,
        PluginIndex(transformResponse = 1.0.some),
        config
      )
    }

    // after it: a response it replaced has nothing left to mask, and costs nothing to scan
    val sensitive = Option.when(config.sensitiveData) {
      slot(
        NgPluginHelper.pluginId[CloudApimSensitiveDataGuard],
        CloudApimSensitiveDataConfig(mode = config.sensitiveDataMode, detectors = config.sensitiveDataDetectors).json.asObject,
        PluginIndex(transformResponse = 2.0.some),
        config
      )
    }

    Seq(gate, bots, patterns, reputation, fail2ban, traffic, contract, waf, uploads, login, objects, response, leakage, sensitive).flatten
  }
}
