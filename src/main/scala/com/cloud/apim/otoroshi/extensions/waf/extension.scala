package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf

import com.cloud.apim.otoroshi.extensions.waf.access.Reader
import com.cloud.apim.otoroshi.extensions.waf.access.BackofficeAccess
import com.cloud.apim.otoroshi.extensions.waf.entities.*
import com.cloud.apim.otoroshi.extensions.waf.reputation.ReputationModule
import com.cloud.apim.otoroshi.extensions.waf.security.SecurityModule
import com.cloud.apim.seclang.impl.utils.StatusCodes
import com.cloud.apim.seclang.model.*
import com.cloud.apim.seclang.scaladsl.SecLang
import com.cloud.apim.seclang.scaladsl.coreruleset.EmbeddedCRSPreset
import com.github.blemale.scaffeine.Scaffeine
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Source, StreamConverters}
import org.apache.pekko.util.ByteString
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.events.AnalyticEvent
import otoroshi.models.*
import otoroshi.next.extensions.*
import otoroshi.security.IdGenerator
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsArray, JsNull, JsNumber, JsObject, JsString, JsValue, Json}
import play.api.mvc.{RequestHeader, Result, Results}
import play.api.{Configuration, Logger}

import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

class WafExtensionDatastores(env: Env, extensionId: AdminExtensionId) {
  val wafConfigDatastore: CloudApimWafConfigDatastore = new KvCloudApimWafConfigDatastore(extensionId, env.datastores.redis, env)
  val wafRulesetDatastore: WafRulesetDatastore        = new KvWafRulesetDatastore(extensionId, env.datastores.redis, env)
  val ruleFeedDatastore: RuleFeedDatastore            = new KvRuleFeedDatastore(extensionId, env.datastores.redis, env)
}

class WafExtensionState() {

  private val logger = Logger("cloud-apim-waf-state")

  private val _configs  = new UnboundedTrieMap[String, CloudApimWafConfig]()
  private val _rulesets = new UnboundedTrieMap[String, WafRuleset]()
  // composed once per change rather than once per request: resolving references on the hot path
  // would put a map walk in front of every single call
  private val _composed = new UnboundedTrieMap[String, ComposedRules]()

  private val _feeds    = new UnboundedTrieMap[String, RuleFeed]()

  def ruleFeed(id: String): Option[RuleFeed] = _feeds.get(id)
  def allRuleFeeds(): Seq[RuleFeed]         = _feeds.values.toSeq
  def updateRuleFeeds(values: Seq[RuleFeed]): Unit = {
    _feeds.addAll(values.map(v => (v.id, v))).remAll(_feeds.keySet.toSeq.diff(values.map(_.id)))
  }

  def config(id: String): Option[CloudApimWafConfig] = _configs.get(id)
  def allConfigs(): Seq[CloudApimWafConfig]          = _configs.values.toSeq
  def ruleset(id: String): Option[WafRuleset]        = _rulesets.get(id)
  def allRulesets(): Seq[WafRuleset]                 = _rulesets.values.toSeq

  def updateConfigs(values: Seq[CloudApimWafConfig]): Unit = {
    _configs.addAll(values.map(v => (v.id, v))).remAll(_configs.keySet.toSeq.diff(values.map(_.id)))
    recompose()
  }

  def updateRulesets(values: Seq[WafRuleset]): Unit = {
    _rulesets.addAll(values.map(v => (v.id, v))).remAll(_rulesets.keySet.toSeq.diff(values.map(_.id)))
    recompose()
  }

  /** The ruleset entities a config resolves to, in the order it lists them. */
  def rulesetsFor(config: CloudApimWafConfig): Seq[WafRuleset] = config.rulesets.flatMap(ruleset)

  /** The rules a config actually runs — its rulesets in order, then its own inline rules. */
  def composedFor(config: CloudApimWafConfig): ComposedRules =
    _composed.getOrElse(config.id, WafRuleComposition.compose(config, ruleset))

  def rulesFor(config: CloudApimWafConfig): Seq[String] = composedFor(config).rules

  private def recompose(): Unit = {
    _composed.remAll(_composed.keySet.toSeq.diff(_configs.keySet.toSeq))
    _configs.values.foreach { config =>
      val composed = WafRuleComposition.compose(config, ruleset)
      // every sync tick lands here. An unchanged composition keeps its instance, because what is
      // built from it (the engine, the blocklist zones) is cached on that identity
      if (!_composed.get(config.id).contains(composed)) {
        // a reference to nothing still compiles and still runs, protecting less than it claims to,
        // so it gets said out loud rather than swallowed
        if (composed.missing.nonEmpty) {
          logger.warn(s"waf config '${config.name}' references unknown rulesets: ${composed.missing.mkString(", ")}")
        }
        // same reasoning: a dial nobody reads is a setting that silently does nothing
        if (composed.crsIgnored) {
          logger.warn(
            s"waf config '${config.name}' sets Core Rule Set options but never imports CRS " +
            s"(no '@import_preset crs' in its rulesets or rules), so they are not applied"
          )
        }
        _composed.put(config.id, composed)
      }
    }
  }
}

class CloudApimWafIntegration(
    env: Env,
    configuration: Configuration,
    geolocate: String => Option[Map[String, String]] = _ => None,
    rbl: (String, String) => Boolean = (_, _) => false
) extends SecLangIntegration {

  private val logger = Logger("cloud-apim-waf")
  private val maxCacheItems = configuration.getOptional[Int]("integration.max-cache-items").getOrElse(1000)
  private val log = configuration.getOptional[Boolean]("integration.log").getOrElse(true)

  private val cache = Scaffeine()
    .expireAfter[String, (CompiledProgram, FiniteDuration)](
      create = (_, value) => value._2,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .maximumSize(maxCacheItems)
    .build[String, (CompiledProgram, FiniteDuration)]()

  override def logDebug(msg: String): Unit = if (log && logger.isDebugEnabled) logger.debug(msg)
  override def logInfo(msg: String): Unit = {
    com.cloud.apim.otoroshi.extensions.waf.tuning.MatchedInputs.logged(msg)
    if (log && logger.isInfoEnabled) logger.info(msg)
  }
  override def logAudit(msg: String): Unit = ()
  override def logError(msg: String): Unit = if (log && logger.isErrorEnabled) logger.error(msg)

  // the rules of a config get the variables they name, see `configEngine`. all the others get none
  override def getEnv: Map[String, String] = Map.empty

  override def getExternalPreset(name: String): Option[SecLangPreset] = None
  override def getCachedProgram(key: String): Option[CompiledProgram] = cache.getIfPresent(key).map(_._1)
  override def putCachedProgram(key: String, program: CompiledProgram, ttl: FiniteDuration): Unit = cache.put(key, (program, ttl))
  override def removeCachedProgram(key: String): Unit = cache.invalidate(key)

  override def audit(ruleId: Int, context: RequestContext, state: RuntimeState, phase: Int, msg: String, logdata: List[String]): Unit = {
    CloudApimWafAuditEvent(ruleId, context, state, phase, msg, logdata).toAnalytics()(using env)
  }

  // @geoLookup: a memory-mapped database read, so answering inline is fine
  override def geoLookup(address: String): Option[Map[String, String]] = geolocate(address)

  // @rbl: what the resolver already knows, the query started otherwise. never waits on dns
  override def rblLookup(address: String, zone: String): Boolean = rbl(address, zone)
}

object CloudApimWafExtension {
  /** The extension id, reachable without an instance — the studio keys its global config on it. */
  val extensionId: AdminExtensionId = AdminExtensionId("cloud-apim.extensions.Waf")
}

class CloudApimWafExtension(val env: Env) extends AdminExtension {

  private lazy val datastores = new WafExtensionDatastores(env, id)
  lazy val states = new WafExtensionState()
  // ip reputation lives in its own module so the waf entities, plugins and storage keys stay untouched
  lazy val reputation = new ReputationModule(env, id, configuration)
  // the decision fabric every detector contributes to, and the one thing that acts on it
  lazy val security = new SecurityModule(env, id, configuration)
  // one console for the whole suite, organised by who is protected rather than by which entity
  // configures it. it stores nothing: a workspace is a rule of the global preset table
  lazy val studio = new com.cloud.apim.otoroshi.extensions.waf.studio.ThreatStudio(env)
  lazy val studioApi = new com.cloud.apim.otoroshi.extensions.waf.studio.ThreatStudioApi(env, this)
  // OPS-2: turns one observed match into an exclusion, having run it first
  lazy val tuning = new com.cloud.apim.otoroshi.extensions.waf.tuning.TuningModule(
    env,
    new com.cloud.apim.otoroshi.extensions.waf.tuning.TuningStates {
      override def config(id: String)                            = states.config(id)
      override def allConfigs()                                  = states.allConfigs()
      override def allRulesets()                                 = states.allRulesets()
      override def rulesetsFor(c: CloudApimWafConfig)            = states.rulesetsFor(c)
      override def rulesFor(c: CloudApimWafConfig)               = states.rulesFor(c)
      override def saveRuleset(ruleset: WafRuleset)              = {
        given ExecutionContext = env.otoroshiExecutionContext
        given Env              = env
        datastores.wafRulesetDatastore.set(ruleset).map { ok =>
          // the state is refreshed on the next sync tick anyway, but a proposal computed against a
          // stale ruleset would allocate an id that was just taken
          if (ok) states.updateRulesets(states.allRulesets().filterNot(_.id == ruleset.id) :+ ruleset)
          ok
        }
      }
      override def saveConfig(config: CloudApimWafConfig)        = {
        given ExecutionContext = env.otoroshiExecutionContext
        given Env              = env
        datastores.wafConfigDatastore.set(config).map { ok =>
          if (ok) states.updateConfigs(states.allConfigs().filterNot(_.id == config.id) :+ config)
          ok
        }
      }
    },
    rules => factory.engine(rules.toList),
    security.sharedState,
    s"${env.storageRoot}:extensions:${id.cleanup}",
    security.nodeId,
    () => security.sharedStateDistributed
  )
  // OPS-3: the same observations, counted over a window instead of sampled
  lazy val learning = new com.cloud.apim.otoroshi.extensions.waf.learning.LearningModule(
    env,
    tuning.states,
    rules => factory.engine(rules.toList),
    security.sharedState,
    s"${env.storageRoot}:extensions:${id.cleanup}",
    security.nodeId,
    () => security.sharedStateDistributed
  )
  // WAF-2, WAF-3: signed rule packs and virtual patches, checked here before they are installed
  lazy val feeds = new com.cloud.apim.otoroshi.extensions.waf.feeds.RuleFeedModule(
    env,
    datastores,
    states,
    rules => {
      // the factory skips a preset it does not know, and the configs a pack is installed in would not run with it
      com.cloud.apim.otoroshi.extensions.waf.rules.RuleCheck
        .unknownPresets(rules.map(rule => ("", rule)), presetExists)
        .headOption
        .foreach(problem => throw new IllegalArgumentException(problem.message))
      factory.engine(rules.toList)
    },
    s"${env.storageRoot}:extensions:${id.cleanup}",
    configuration
  )
  private val logger = Logger("cloud-apim-waf-extension")
  private val presets: Map[String, SecLangPreset] = Map("crs" -> EmbeddedCRSPreset.embedded)
  private val config = SecLangEngineConfig.default
  private val integration = new CloudApimWafIntegration(
    env,
    configuration,
    ip => reputation.geolocate(ip).map(_.seclang),
    (ip, zone) => reputation.rbl.listed(ip, zone)
  )

  // the blocklist zones a config's rules name, so they can be asked about before the engine runs.
  // keyed on the composed rules themselves: they are recomposed, as a new list, whenever they change
  private val _rblZones = new scala.collection.concurrent.TrieMap[String, (Seq[String], Seq[String])]()

  def rblZones(config: CloudApimWafConfig): Seq[String] = {
    val rules = states.rulesFor(config)
    _rblZones.get(config.id) match {
      case Some((cached, zones)) if cached eq rules => zones
      case _                                        =>
        val zones = com.cloud.apim.otoroshi.extensions.waf.reputation.RblResolver.zonesIn(rules)
        _rblZones.put(config.id, (rules, zones))
        zones
    }
  }

  /** Builds engines for any rules, those a caller sends included: they see nothing of the environment of the process. */
  val factory = SecLang.factory(presets, config, integration)

  /** The engine of a config, whose rules see the environment variables they name. */
  private def configEngine(rules: List[String]) = {
    val environment = com.cloud.apim.otoroshi.extensions.waf.rules.RuleEnvironment.of(rules)
    if (environment.isEmpty) factory.engine(rules)
    else SecLang.factory(presets, config, new com.cloud.apim.otoroshi.extensions.waf.rules.WithEnvironment(integration, environment)).engine(rules)
  }

  def presetExists(name: String): Boolean = presets.contains(name) || integration.getExternalPreset(name).isDefined

  /**
   * What a route does when the WAF it asks for cannot run — the extension off, the config missing,
   * its rules not compiling. Off by default: such a request is refused, not let through uninspected.
   */
  lazy val failOpen: Boolean = configuration.getOptional[Boolean]("waf.fail-open").getOrElse(false)

  private val engines = new com.cloud.apim.otoroshi.extensions.waf.rules.EngineCache(
    rules => configEngine(rules.toList),
    presetExists,
    (id, reason) => {
      // said once per change of the rules, with what it does to the traffic: the requests themselves
      // only get an empty 503, or nothing at all
      val config = states.config(id)
      val name   = config.map(_.name).getOrElse(id)
      if (failOpen || config.exists(!_.block)) {
        logger.error(s"waf config '$name' does not compile and is not applied, its routes go through uninspected: $reason")
      } else {
        logger.error(s"waf config '$name' does not compile, its routes answer 503 until it does (waf.fail-open is off): $reason")
      }
    }
  )

  /** The engine a config runs, built when its rules change; `Left` says why it does not compile. */
  def engineFor(config: CloudApimWafConfig): Either[String, com.cloud.apim.otoroshi.extensions.waf.rules.SharedWafEngine] =
    engines.engineFor(config.id, states.composedFor(config))

  override def id: AdminExtensionId = CloudApimWafExtension.extensionId
  override def name: String = "Cloud APIM - Threat Protection Suite"
  override def description: Option[String] = "A threat protection suite for Otoroshi: a JVM implementation of a WAF with ModSecurity SecLang support and the OWASP CRS, plus ip reputation from threat intelligence feeds and CrowdSec".some
  override def enabled: Boolean = env.isDev || configuration.getOptional[Boolean]("enabled").getOrElse(false)

  override def start(): Unit = {
    logger.info("the 'Cloud APIM - Threat Protection Suite' extension is enabled !")
    reputation.start()
    security.start()
    tuning.start()
    learning.start()
    feeds.start()
  }

  override def stop(): Unit = {
    reputation.stop()
    security.stop()
    tuning.stop()
    learning.stop()
    feeds.stop()
  }

  override def frontendExtensions(): Seq[AdminExtensionFrontendExtension] = Seq(
    AdminExtensionFrontendExtension(
      path = "/extensions/assets/cloud-apim/extensions/waf/extension.js"
    )
  )

  override def syncStates(): Future[Unit] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Env              = env
    for {
      rulesets <- datastores.wafRulesetDatastore.findAllAndFillSecrets()
      configs  <- datastores.wafConfigDatastore.findAllAndFillSecrets()
      feeds    <- datastores.ruleFeedDatastore.findAllAndFillSecrets()
      _        <- reputation.syncStates()
      _        <- security.syncStates()
    } yield {
      // rulesets first: composing a config against a stale ruleset map would be wrong for one tick
      states.updateRulesets(rulesets)
      states.updateConfigs(configs)
      states.updateRuleFeeds(feeds)
      engines.retain(configs.map(_.id).toSet)
      com.cloud.apim.otoroshi.extensions.waf.analytics.SecurityDashboard.seedIfMissing()
      ()
    }
  }

  override def analyticsQueries(): Seq[otoroshi.next.analytics.queries.AnalyticsQuery] =
    com.cloud.apim.otoroshi.extensions.waf.analytics.SecurityQueries.all

  // without this the suite's events reach whatever log pipeline the operator built and never a
  // table anyone can query, which is what left `analyticsQueries()` with nothing to read
  override def analyticsProjections(): Seq[otoroshi.next.analytics.exporter.AnalyticsProjection] =
    Seq(
      com.cloud.apim.otoroshi.extensions.waf.analytics.CloudApimSecurityEventProjection,
      com.cloud.apim.otoroshi.extensions.waf.analytics.CloudApimWafTrailEventProjection
    )

  override def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = {
    Seq(
      AdminExtensionEntity(CloudApimWafConfig.resource(env, datastores, states)),
      AdminExtensionEntity(WafRuleset.resource(env, datastores, states)),
      AdminExtensionEntity(RuleFeed.resource(env, datastores, states)),
    ) ++ reputation.entities() ++ security.entities()
  }

  def getResourceCode(path: String): String = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Materializer     = env.otoroshiMaterializer
    env.environment.resourceAsStream(path)
      .map(stream => StreamConverters.fromInputStream(() => stream).runFold(ByteString.empty)(_++_).awaitf(10.seconds).utf8String)
      .getOrElse(s"'resource ${path} not found !'")
  }

  lazy val wafConfigsPageCode = getResourceCode("cloudapim/extensions/waf/WafConfigsPage.js")
  lazy val imgCode = getResourceCode("cloudapim/extensions/waf/icon.svg")
  lazy val reputationPagesCode = getResourceCode("cloudapim/extensions/waf/ReputationPages.js")
  lazy val reputationImgCode = getResourceCode("cloudapim/extensions/waf/reputation-icon.svg")
  lazy val securityPagesCode = getResourceCode("cloudapim/extensions/waf/SecurityPages.js")
  lazy val wafRulesetsPageCode = getResourceCode("cloudapim/extensions/waf/WafRulesetsPage.js")
  lazy val posturePageCode = getResourceCode("cloudapim/extensions/waf/PosturePage.js")
  lazy val tuningPageCode = getResourceCode("cloudapim/extensions/waf/TuningPage.js")
  lazy val learningPageCode = getResourceCode("cloudapim/extensions/waf/LearningPage.js")
  lazy val homePageCode = getResourceCode("cloudapim/extensions/waf/HomePage.js")

  override def assets(): Seq[AdminExtensionAssetRoute] = studio.assetRoutes ++ Seq(
    AdminExtensionAssetRoute(
      path = "/extensions/assets/cloud-apim/extensions/waf/icon.svg",
      handle = (_: AdminExtensionRouterContext[AdminExtensionAssetRoute], _: RequestHeader) => {
        Results.Ok(imgCode).as("image/svg+xml").vfuture
      }
    ),
    AdminExtensionAssetRoute(
      path = "/extensions/assets/cloud-apim/extensions/waf/reputation-icon.svg",
      handle = (_: AdminExtensionRouterContext[AdminExtensionAssetRoute], _: RequestHeader) => {
        Results.Ok(reputationImgCode).as("image/svg+xml").vfuture
      }
    ),
    AdminExtensionAssetRoute(
      path = "/extensions/assets/cloud-apim/extensions/waf/extension.js",
      handle = (_: AdminExtensionRouterContext[AdminExtensionAssetRoute], _: RequestHeader) => {
        Results.Ok(
          s"""(function() {
             |  const extensionId = "${id.value}";
             |  Otoroshi.registerExtension(extensionId, false, (ctx) => {
             |
             |    const dependencies = ctx.dependencies;
             |
             |    const React     = dependencies.react;
             |    const _         = dependencies.lodash;
             |    const Component = React.Component;
             |    const uuid      = dependencies.uuid;
             |    const Table     = dependencies.Components.Inputs.Table;
             |    const TextInput = dependencies.Components.Inputs.TextInput;
             |    const SelectInput = dependencies.Components.Inputs.SelectInput;
             |    const MonacoInput = dependencies.Components.Inputs.MonacoInput;
             |    const BackOfficeServices = dependencies.BackOfficeServices;
             |
             |    ${wafConfigsPageCode}
             |
             |    ${wafRulesetsPageCode}
             |
             |    ${reputationPagesCode}
             |
             |    ${securityPagesCode}
             |
             |    ${posturePageCode}
             |
             |    ${tuningPageCode}
             |
             |    ${learningPageCode}
             |
             |    ${homePageCode}
             |
             |    return {
             |      id: extensionId,
             |      categories:[{
             |        title: 'Threat Protection',
             |        description: 'Web application firewall, ip reputation and threat intelligence for Otoroshi',
             |        features: [
             |          {
             |            title: 'Threat Studio',
             |            description: 'One console for the whole suite, by workspace: coverage, analytics and arming',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/threat-studio',
             |            display: () => true,
             |            icon: () => 'fa-wand-magic-sparkles',
             |          },
             |          {
             |            title: 'Overview',
             |            description: 'What this is, and what to do next on this install',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/waf/home',
             |            display: () => true,
             |            icon: () => 'fa-shield-halved',
             |          },
             |          {
             |            title: 'WAF configs',
             |            description: 'ModSecurity SecLang rules and the OWASP Core Rule Set',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/waf/wafconfigs',
             |            display: () => true,
             |            icon: () => 'fa-atom',
             |          },
             |          {
             |            title: 'WAF rulesets',
             |            description: 'Reusable bodies of SecLang, shared across configs',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/waf/wafrulesets',
             |            display: () => true,
             |            icon: () => 'fa-layer-group',
             |          },
             |          {
             |            title: 'Route posture',
             |            description: 'Which routes are protected, in which mode',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/waf/posture',
             |            display: () => true,
             |            icon: () => 'fa-clipboard-check',
             |          },
             |          {
             |            title: 'WAF tuning',
             |            description: 'Turn a false positive into a verified exclusion',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/waf/tuning',
             |            display: () => true,
             |            icon: () => 'fa-wand-magic-sparkles',
             |          },
             |          {
             |            title: 'WAF learning mode',
             |            description: 'Measure a window, then decide about arming',
             |            absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |            link: '/extensions/cloud-apim/waf/learning',
             |            display: () => true,
             |            icon: () => 'fa-graduation-cap',
             |          },
             |          ...ReputationFeatures,
             |          ...SecurityFeatures
             |        ]
             |      }],
             |      features: [
             |        {
             |          title: 'Threat Studio',
             |          description: 'One console for the whole suite, by workspace: coverage, analytics and arming',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/threat-studio',
             |          display: () => true,
             |          icon: () => 'fa-wand-magic-sparkles',
             |        },
             |        {
             |          title: 'Threat Protection',
             |          description: 'What this is, and what to do next on this install',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/waf/home',
             |          display: () => true,
             |          icon: () => 'fa-shield-halved',
             |        },
             |        {
             |          title: 'WAF configs',
             |          description: 'ModSecurity SecLang rules and the OWASP Core Rule Set',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/waf/wafconfigs',
             |          display: () => true,
             |          icon: () => 'fa-atom',
             |        },
             |        {
             |          title: 'WAF rulesets',
             |          description: 'Reusable bodies of SecLang, shared across configs',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/waf/wafrulesets',
             |          display: () => true,
             |          icon: () => 'fa-layer-group',
             |        },
             |        {
             |          title: 'Route posture',
             |          description: 'Which routes are protected, in which mode',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/waf/posture',
             |          display: () => true,
             |          icon: () => 'fa-clipboard-check',
             |        },
             |        {
             |          title: 'WAF tuning',
             |          description: 'Turn a false positive into a verified exclusion',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/waf/tuning',
             |          display: () => true,
             |          icon: () => 'fa-wand-magic-sparkles',
             |        },
             |        {
             |          title: 'WAF learning mode',
             |          description: 'Measure a window, then decide about arming',
             |          absoluteImg: '/extensions/assets/cloud-apim/extensions/waf/icon.svg',
             |          link: '/extensions/cloud-apim/waf/learning',
             |          display: () => true,
             |          icon: () => 'fa-graduation-cap',
             |        },
             |        ...ReputationFeatures,
             |        ...SecurityFeatures
             |      ],
             |      sidebarItems: [
             |        {
             |          title: 'Threat Studio',
             |          text: 'One console for the whole suite, by workspace',
             |          path: 'extensions/cloud-apim/threat-studio',
             |          icon: 'wand-magic-sparkles'
             |        },
             |        {
             |          title: 'Threat Protection',
             |          text: 'What this is, and what to do next',
             |          path: 'extensions/cloud-apim/waf/home',
             |          icon: 'shield-halved'
             |        },
             |        {
             |          title: 'WAF configs',
             |          text: 'ModSecurity SecLang rules and the OWASP Core Rule Set',
             |          path: 'extensions/cloud-apim/waf/wafconfigs',
             |          icon: 'atom'
             |        },
             |        {
             |          title: 'WAF rulesets',
             |          text: 'Reusable bodies of SecLang, shared across configs',
             |          path: 'extensions/cloud-apim/waf/wafrulesets',
             |          icon: 'layer-group'
             |        },
             |        {
             |          title: 'Route posture',
             |          text: 'Which routes are protected, in which mode',
             |          path: 'extensions/cloud-apim/waf/posture',
             |          icon: 'clipboard-check'
             |        },
             |        {
             |          title: 'WAF tuning',
             |          text: 'Turn a false positive into a verified exclusion',
             |          path: 'extensions/cloud-apim/waf/tuning',
             |          icon: 'wand-magic-sparkles'
             |        },
             |        {
             |          title: 'WAF learning mode',
             |          text: 'Measure a window, then decide about arming',
             |          path: 'extensions/cloud-apim/waf/learning',
             |          icon: 'graduation-cap'
             |        },
             |        ...ReputationSidebarItems,
             |        ...SecuritySidebarItems
             |      ],
             |      searchItems: [
             |        {
             |          action: () => {
             |            window.location.href = `/extensions/cloud-apim/threat-studio`
             |          },
             |          env: React.createElement('span', { className: "fas fa-wand-magic-sparkles" }, null),
             |          label: 'Threat Studio',
             |          value: 'threatstudio',
             |        },
             |        {
             |          action: () => {
             |            window.location.href = `/bo/dashboard/extensions/cloud-apim/waf/home`
             |          },
             |          env: React.createElement('span', { className: "fas fa-shield-halved" }, null),
             |          label: 'Cloud APIM Threat Protection - Overview',
             |          value: 'securitysuite',
             |        },
             |        {
             |          action: () => {
             |            window.location.href = `/bo/dashboard/extensions/cloud-apim/waf/wafconfigs`
             |          },
             |          env: React.createElement('span', { className: "fas fa-atom" }, null),
             |          label: 'Cloud APIM Threat Protection - WAF configs',
             |          value: 'wafconfigs',
             |        },
             |        {
             |          action: () => {
             |            window.location.href = `/bo/dashboard/extensions/cloud-apim/waf/posture`
             |          },
             |          env: React.createElement('span', { className: "fas fa-clipboard-check" }, null),
             |          label: 'Cloud APIM Threat Protection - Route posture',
             |          value: 'posture',
             |        },
             |        {
             |          action: () => {
             |            window.location.href = `/bo/dashboard/extensions/cloud-apim/waf/tuning`
             |          },
             |          env: React.createElement('span', { className: "fas fa-wand-magic-sparkles" }, null),
             |          label: 'Cloud APIM Threat Protection - WAF tuning',
             |          value: 'tuning',
             |        },
             |        {
             |          action: () => {
             |            window.location.href = `/bo/dashboard/extensions/cloud-apim/waf/learning`
             |          },
             |          env: React.createElement('span', { className: "fas fa-graduation-cap" }, null),
             |          label: 'Cloud APIM Threat Protection - WAF learning mode',
             |          value: 'learning',
             |        },
             |        {
             |          action: () => {
             |            window.location.href = `/bo/dashboard/extensions/cloud-apim/waf/wafrulesets`
             |          },
             |          env: React.createElement('span', { className: "fas fa-layer-group" }, null),
             |          label: 'Cloud APIM Threat Protection - WAF rulesets',
             |          value: 'wafrulesets',
             |        },
             |        ...ReputationSearchItems,
             |        ...SecuritySearchItems
             |      ],
             |      routes: [
             |        {
             |          path: '/extensions/cloud-apim/threat-studio',
             |          component: (props) => {
             |            window.location.href = '/extensions/cloud-apim/threat-studio';
             |            return null;
             |          },
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/home',
             |          component: (props) => {
             |            return React.createElement(SecurityHomePage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/wafconfigs/:taction/:titem',
             |          component: (props) => {
             |            return React.createElement(WafConfigsPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/wafconfigs/:taction',
             |          component: (props) => {
             |            return React.createElement(WafConfigsPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/wafconfigs',
             |          component: (props) => {
             |            return React.createElement(WafConfigsPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/wafrulesets/:taction/:titem',
             |          component: (props) => {
             |            return React.createElement(WafRulesetsPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/wafrulesets/:taction',
             |          component: (props) => {
             |            return React.createElement(WafRulesetsPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/wafrulesets',
             |          component: (props) => {
             |            return React.createElement(WafRulesetsPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/posture',
             |          component: (props) => {
             |            return React.createElement(SecurityPosturePage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/tuning',
             |          component: (props) => {
             |            return React.createElement(WafTuningPage, props, null)
             |          }
             |        },
             |        {
             |          path: '/extensions/cloud-apim/waf/learning',
             |          component: (props) => {
             |            return React.createElement(WafLearningPage, props, null)
             |          }
             |        },
             |        ...ReputationRoutes,
             |        ...SecurityRoutes
             |      ]
             |    }
             |  });
             |})();
             |""".stripMargin).as("application/javascript").vfuture
      }
    )
  )

  override def adminApiRoutes(): Seq[AdminExtensionAdminApiRoute] = security.adminApiRoutes() ++ studioApi.routes

  // every route goes through the guard, so one added later is closed by default
  override def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = BackofficeAccess.guard(rawBackofficeRoutes)(using env)

  /**
   * The routes as their modules declare them, before the guard: the studio api serves the same
   * handlers on the admin api, with its own checks on who calls.
   */
  lazy val rawBackofficeRoutes: Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/waf/utils/_compile",
      wantsBody = true,
      handle = (_, _, user, body) => handleCompile(body, Reader.of(user)(using env))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/waf/utils/_test",
      wantsBody = true,
      handle = (_, _, _, body) => handleTest(body)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/waf/utils/_rules",
      wantsBody = true,
      handle = (_, _, user, body) => handleDescribeRules(body, Reader.of(user)(using env))
    ),
  ) ++ reputation.backofficeAuthRoutes() ++ security.backofficeAuthRoutes() ++ tuning.backofficeAuthRoutes() ++ learning.backofficeAuthRoutes() ++ feeds.backofficeAuthRoutes() ++ studio.backofficeRoutes

  def handleCompile(body: Option[Source[ByteString, ?]], reader: Reader): Future[Result] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Materializer     = env.otoroshiMaterializer
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
        // a ruleset the reader may not read is one it does not know: an error quotes the rules
        Results.Ok(compileReport(bodyRaw.utf8String.parseJson, id => states.ruleset(id).filter(reader.reads)))
      }
    }).recover {
      case e: Throwable => {
        logger.error("could not compile the submitted waf config", e)
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  /**
   * Whether a config, as submitted, compiles to what the gateway would run.
   *
   * The composition is the runtime's own — referenced rulesets in order, the Core Rule Set options,
   * the inline rules — and it is checked element by element, presets included, the way the engine
   * reads it. Then the engine is built for real: what passes here is what a route would load.
   */
  def compileReport(bodyJson: JsValue, ruleset: String => Option[WafRuleset] = states.ruleset): JsObject = {
    val draft    = CloudApimWafConfig(
      id = "_compile",
      name = "_compile",
      rulesets = bodyJson.select("rulesets").asOpt[Seq[String]].getOrElse(Seq.empty).filter(_.trim.nonEmpty),
      rules = bodyJson.select("rules").asOpt[Seq[String]].getOrElse(Seq.empty),
      crs = CrsSettings.read(bodyJson.select("crs").asOpt[JsValue].getOrElse(Json.obj()))
    )
    val composed = WafRuleComposition.compose(draft, ruleset)
    val problems = com.cloud.apim.otoroshi.extensions.waf.rules.RuleCheck.check(composed.labelled, presetExists)
    val built    =
      if (problems.nonEmpty) Left(problems.map(_.text).mkString("\n"))
      else Try(factory.engine(composed.rules.toList)).toEither.left.map(e => Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
    built match {
      case Left(error) =>
        Json.obj("done" -> false, "error" -> error, "errors" -> JsArray(problems.map(_.json)))
      case Right(_)    =>
        Json.obj(
          "done"             -> true,
          "missing_rulesets" -> composed.missing,
          "crs_ignored"      -> composed.crsIgnored,
          "warning"          -> Option
            .when(composed.crsIgnored)(
              "This config sets Core Rule Set options but never imports CRS, so they do nothing. " +
              "Add '@import_preset crs' to a ruleset or to the rules below."
            )
            .map(JsString.apply)
            .getOrElse(JsNull)
            .asInstanceOf[JsValue]
        )
    }
  }

  /**
   * What a list of rule ids means: `{ "ids": [942100, 901100] }` → `{ "results": { "942100": {...} } }`.
   *
   * Batched, because a trail shows dozens of ids at once. An id no ruleset of the install defines is
   * simply absent from the answer.
   */
  def handleDescribeRules(body: Option[Source[ByteString, ?]], reader: Reader): Future[Result] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Materializer     = env.otoroshiMaterializer
    body match {
      case None             => Results.BadRequest(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) =>
        bodySource.runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
          val ids     = bodyRaw.utf8String.parseJson.select("ids").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap {
            case JsNumber(n) => Some(n.toInt)
            case JsString(s) => s.trim.toIntOption
            case _           => None
          }.distinct.take(1000)
          val results = com.cloud.apim.otoroshi.extensions.waf.rules.RuleCatalog.describe(ids, states.allRulesets().filter(reader.reads), states.allConfigs().filter(reader.reads))
          Results.Ok(Json.obj("done" -> true, "results" -> JsObject(results.map { case (id, info) => id.toString -> info.json })))
        }
    }
  }

  def handleTest(body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Materializer     = env.otoroshiMaterializer
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        val rules = bodyJson.select("rules").asOpt[List[String]].getOrElse(List.empty)
        val request = bodyJson.select("request").asOpt[JsObject].getOrElse(Json.obj())
        val status = request.select("status").asOptInt
        val statusTxt = status.flatMap(s => StatusCodes.get(s))
        val requestCtx = RequestContext(
          method = request.select("method").asOptString.getOrElse("GET"),
          uri = request.select("uri").asOptString.getOrElse("/"),
          headers = com.cloud.apim.seclang.model.Headers(request.select("headers").asOpt[Map[String, String]].map(_.view.mapValues(List(_)).toMap).getOrElse(Map.empty)),
          cookies = request.select("cookies").asOpt[Map[String, String]].map(_.view.mapValues(List(_)).toMap).getOrElse(Map.empty),
          query = request.select("query").asOpt[Map[String, String]].map(_.view.mapValues(List(_)).toMap).getOrElse(Map.empty),
          body = request.select("body").asOpt[String].map(s => com.cloud.apim.seclang.model.ByteString(s)),
          status = status,
          statusTxt = statusTxt,
          remoteAddr = "127.0.0.0",
          remotePort = 56136,
          protocol = request.select("protocol").asOptString.getOrElse("HTTP/1.1"),
        )
        if (logger.isDebugEnabled) logger.debug(s"testing waf rules against ${requestCtx.json.stringify}")
        // the factory's own failure on a rule that does not parse is a bare `None.get`
        com.cloud.apim.otoroshi.extensions.waf.rules.RuleCheck.check(rules.zipWithIndex.map { case (r, i) => (s"rule ${i + 1}", r) }, presetExists) match {
          case problems if problems.nonEmpty =>
            Results.Ok(Json.obj("done" -> false, "error" -> problems.map(_.text).mkString("\n"))).vfuture
          case _                             =>
            val res = factory.engine(rules).evaluate(requestCtx, List(1, 2, 3, 4, 5))
            Results.Ok(Json.obj("done" -> true, "result" -> res.json)).vfuture
        }
      }
    }).recover {
      case e: Throwable => {
        logger.error("could not test the submitted waf rules", e)
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }
}


case class CloudApimWafAuditEvent(ruleId: Int, context: RequestContext, state: RuntimeState, phase: Int, msg: String, logdata: List[String]) extends AnalyticEvent {

  // the engine calls back with the request context alone, so the plugin put the route on it
  override def `@service`: String            =
    context.variables.getOrElse(otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.RequestContextBuilder.RouteNameVariable, "--")
  override def `@serviceId`: String          =
    context.variables.getOrElse(otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.RequestContextBuilder.RouteIdVariable, "--")
  def `@id`: String                          = IdGenerator.uuid
  def `@timestamp`: org.joda.time.DateTime   = timestamp
  def `@type`: String                        = "CloudApimWafAuditEvent"
  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None

  private val timestamp = DateTime.now()

  override def toJson(using _env: Env): JsValue = {
    Json.obj(
      "@id"        -> `@id`,
      "@timestamp" -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(timestamp),
      "@type"      -> "CloudApimWafAuditEvent",
      "@product"   -> "otoroshi",
      "@serviceId" -> `@serviceId`,
      "@service"   -> `@service`,
      "@env"       -> _env.env,
      "rule_id"     -> ruleId,
      "phase"     -> phase,
      "msg"     -> msg,
      "logdata"     -> logdata,
    )
  }
}
