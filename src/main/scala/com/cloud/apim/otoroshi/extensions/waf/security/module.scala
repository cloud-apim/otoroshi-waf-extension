package com.cloud.apim.otoroshi.extensions.waf.security

import com.cloud.apim.otoroshi.extensions.waf.access.Reader
import com.cloud.apim.otoroshi.extensions.waf.challenge.ChallengeService
import com.cloud.apim.otoroshi.extensions.waf.bots.{BotVerificationSettings, BotVerifier}
import com.cloud.apim.otoroshi.extensions.waf.entities.*
import com.cloud.apim.otoroshi.extensions.waf.patterns.*
import com.cloud.apim.otoroshi.extensions.waf.reputation.WafDetectionRelay
import org.apache.pekko.actor.Cancellable
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.events.AuditEvent
import otoroshi.models.{BackOfficeUser, EntityLocation, EntityLocationSupport}
import otoroshi.next.extensions.*
import otoroshi.security.IdGenerator
import otoroshi.storage.BasicStore
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{Result, Results}
import play.api.{Configuration, Logger}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * One operator action on the incident console, recorded.
 *
 * Bans, unbans and allowlist entries are the decisions in this product that most need a name
 * against them: they are taken under pressure, they change what the gateway does to real callers,
 * and the person who took one is rarely the person asked about it a week later.
 */
case class CloudApimWafSecurityAudit(
    user: Option[BackOfficeUser],
    action: String,
    ref: Option[IdentityRef],
    detail: JsObject
) extends AuditEvent {

  override def `@type`: String               = "CloudApimWafSecurityAudit"
  override def `@service`: String            = "Otoroshi"
  override def `@serviceId`: String          = "--"
  val `@id`: String                          = IdGenerator.uuid
  val `@timestamp`: DateTime                 = DateTime.now()
  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None

  override def toJson(using _env: Env): JsValue = Json.obj(
    "@id"        -> `@id`,
    "@timestamp" -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
    "@type"      -> `@type`,
    "@product"   -> "otoroshi",
    "@serviceId" -> `@serviceId`,
    "@service"   -> `@service`,
    "audit"      -> "SECURITY_OPERATOR_ACTION",
    "user"       -> user.map(u => Json.obj("name" -> u.name, "email" -> u.email)).getOrElse(JsNull).asValue,
    "action"     -> action,
    "ref"        -> ref.map(r => JsString(r.key)).getOrElse(JsNull).asInstanceOf[JsValue],
    "detail"     -> detail
  )
}

class SecurityDatastores(env: Env, extensionId: AdminExtensionId) {
  val threatPolicyDatastore: ThreatPolicyDatastore =
    new KvThreatPolicyDatastore(extensionId, env.datastores.redis, env)
  val challengeProviderDatastore: ChallengeProviderDatastore =
    new KvChallengeProviderDatastore(extensionId, env.datastores.redis, env)
  val botPolicyDatastore: BotPolicyDatastore =
    new KvBotPolicyDatastore(extensionId, env.datastores.redis, env)
  val honeypotPolicyDatastore: HoneypotPolicyDatastore =
    new KvHoneypotPolicyDatastore(extensionId, env.datastores.redis, env)
  val alertRuleDatastore: AlertRuleDatastore =
    new KvAlertRuleDatastore(extensionId, env.datastores.redis, env)
  val malwareScannerDatastore: MalwareScannerDatastore =
    new KvMalwareScannerDatastore(extensionId, env.datastores.redis, env)
  val apiContractDatastore: ApiContractDatastore =
    new KvApiContractDatastore(extensionId, env.datastores.redis, env)
  val threatAdvisorDatastore: ThreatAdvisorDatastore =
    new KvThreatAdvisorDatastore(extensionId, env.datastores.redis, env)
}

class SecurityState {
  private val _policies   = new UnboundedTrieMap[String, ThreatPolicy]()
  private val _challenges = new UnboundedTrieMap[String, ChallengeProvider]()
  private val _bots       = new UnboundedTrieMap[String, BotPolicy]()
  private val _honeypots  = new UnboundedTrieMap[String, HoneypotPolicy]()
  private val _alerts     = new UnboundedTrieMap[String, AlertRule]()
  private val _scanners   = new UnboundedTrieMap[String, MalwareScanner]()
  private val _contracts  = new UnboundedTrieMap[String, ApiContract]()
  private val _advisors   = new UnboundedTrieMap[String, ThreatAdvisor]()

  def threatAdvisor(id: String): Option[ThreatAdvisor] = _advisors.get(id)
  def allThreatAdvisors(): Seq[ThreatAdvisor]         = _advisors.values.toSeq
  def updateThreatAdvisors(values: Seq[ThreatAdvisor]): Unit = {
    _advisors.addAll(values.map(v => (v.id, v))).remAll(_advisors.keySet.toSeq.diff(values.map(_.id)))
  }

  def apiContract(id: String): Option[ApiContract] = _contracts.get(id)
  def allApiContracts(): Seq[ApiContract]         = _contracts.values.toSeq
  def updateApiContracts(values: Seq[ApiContract]): Unit = {
    _contracts.addAll(values.map(v => (v.id, v))).remAll(_contracts.keySet.toSeq.diff(values.map(_.id)))
  }

  def malwareScanner(id: String): Option[MalwareScanner] = _scanners.get(id)
  def allMalwareScanners(): Seq[MalwareScanner]         = _scanners.values.toSeq
  def updateMalwareScanners(values: Seq[MalwareScanner]): Unit = {
    _scanners.addAll(values.map(v => (v.id, v))).remAll(_scanners.keySet.toSeq.diff(values.map(_.id)))
  }

  def alertRule(id: String): Option[AlertRule] = _alerts.get(id)
  def allAlertRules(): Seq[AlertRule]         = _alerts.values.toSeq
  def updateAlertRules(values: Seq[AlertRule]): Unit = {
    _alerts.addAll(values.map(v => (v.id, v))).remAll(_alerts.keySet.toSeq.diff(values.map(_.id)))
  }

  def botPolicy(id: String): Option[BotPolicy] = _bots.get(id)
  def allBotPolicies(): Seq[BotPolicy]         = _bots.values.toSeq
  def updateBotPolicies(values: Seq[BotPolicy]): Unit = {
    _bots.addAll(values.map(v => (v.id, v))).remAll(_bots.keySet.toSeq.diff(values.map(_.id)))
  }

  def honeypotPolicy(id: String): Option[HoneypotPolicy] = _honeypots.get(id)
  def allHoneypotPolicies(): Seq[HoneypotPolicy]         = _honeypots.values.toSeq
  def updateHoneypotPolicies(values: Seq[HoneypotPolicy]): Unit = {
    _honeypots.addAll(values.map(v => (v.id, v))).remAll(_honeypots.keySet.toSeq.diff(values.map(_.id)))
  }


  def challengeProvider(id: String): Option[ChallengeProvider] = _challenges.get(id)
  def allChallengeProviders(): Seq[ChallengeProvider]          = _challenges.values.toSeq
  def updateChallengeProviders(values: Seq[ChallengeProvider]): Unit = {
    _challenges.addAll(values.map(v => (v.id, v))).remAll(_challenges.keySet.toSeq.diff(values.map(_.id)))
  }

  def threatPolicy(id: String): Option[ThreatPolicy] = _policies.get(id)
  def allThreatPolicies(): Seq[ThreatPolicy]         = _policies.values.toSeq
  def updateThreatPolicies(values: Seq[ThreatPolicy]): Unit = {
    _policies.addAll(values.map(v => (v.id, v))).remAll(_policies.keySet.toSeq.diff(values.map(_.id)))
  }
}

/**
 * The decision fabric: CORE-1 to CORE-4.
 *
 * Detectors contribute signals to a shared score ([[ThreatBus]]), one engine turns that score into
 * a graded action ([[ThreatPolicy]]), bans are held cluster-wide ([[BanStore]]) and fed by a
 * cross-request memory ([[ThreatLedger]]), and everything that happens is emitted in one normalised
 * shape and correlated into incidents ([[IncidentCorrelator]]).
 */
class SecurityModule(env: Env, extensionId: AdminExtensionId, configuration: Configuration) {

  private given ExecutionContext = env.otoroshiExecutionContext
  private given Materializer     = env.otoroshiMaterializer

  private val logger = Logger("cloud-apim-waf-security")

  val nodeId: String = s"${env.name}-${IdGenerator.token(8)}"

  private val enabled: Boolean =
    configuration.getOptional[Boolean]("security.enabled").getOrElse(true)
  private val tickInterval: FiniteDuration =
    configuration.getOptional[Long]("security.tick-interval-seconds").getOrElse(10L).max(1L).seconds
  private val incidentWindow: FiniteDuration =
    configuration.getOptional[Long]("security.incident-window-seconds").getOrElse(1800L).max(60L).seconds

  private val ledgerSettings: LedgerSettings = LedgerSettings(
    enabled = configuration.getOptional[Boolean]("security.ledger.enabled").getOrElse(true),
    window = configuration.getOptional[Long]("security.ledger.window-seconds").getOrElse(3600L).max(60L).seconds,
    banThreshold = configuration.getOptional[Int]("security.ledger.ban-threshold").getOrElse(100).max(1),
    banDuration = configuration.getOptional[Long]("security.ledger.ban-duration-seconds").getOrElse(3600L).max(1L).seconds
  )

  private val datastores = new SecurityDatastores(env, extensionId)

  /** BEH-5: the requests this node is holding, in a tarpit or before a slow refusal. */
  val tarpit: TarpitGate =
    new TarpitGate(configuration.getOptional[Int]("security.tarpit.max-held-connections").getOrElse(1000).max(0))

  /**
   * Where bans and the ledger actually live.
   *
   * Otoroshi's own storage can be in-memory or file-backed, in which case nothing written to it is
   * shared between nodes — and a ban registry that is not shared is not a ban registry. Pointing
   * `security.redis-uri` at a redis makes distribution independent of the storage backend, through
   * the same stateful client manager the distributed rate limiter uses. Without it, this falls back
   * to Otoroshi's storage, which is genuinely distributed only when that storage is.
   */
  private val distributedRedisUri: Option[String] =
    configuration.getOptional[String]("security.redis-uri").map(_.trim).filter(_.nonEmpty)
  private val redisClientId: String = s"cloud-apim-security-${extensionId.cleanup}"

  def redis(): otoroshi.storage.RedisLike = distributedRedisUri match {
    case Some(uri) =>
      env.statefulClientsManager.client(
        redisClientId,
        otoroshi.statefulclients.DistributedRateLimiterLettuceStatefulClientConfig(uri)
      )
    case None      => env.datastores.redis
  }

  private val keyPrefix: String = s"${env.storageRoot}:extensions:${extensionId.cleanup}"

  val sharedState: SharedStateStore = new RedisSharedStateStore(() => redis())(using env.otoroshiExecutionContext, env)

  /**
   * Whether what one node writes to the shared state is visible to the others.
   *
   * The leader/worker case is the one that surprises people. A worker never talks to the configured
   * storage backend at all: Otoroshi hands it a `SwappableInMemoryDataStores` whose contents are
   * replaced from the leader on every sync, and nothing under `:extensions:` is on the short list of
   * keys that survive a swap. So a worker's writes are wiped seconds later and never reach the node
   * serving the admin api — whatever the backend is. Only a dedicated `security.redis-uri` makes the
   * shared state genuinely shared once the cluster is split in two.
   */
  lazy val sharedStateDistributed: Boolean =
    distributedRedisUri.isDefined || (!env.clusterConfig.mode.clusterActive && env.datastores.redis.optimized)

  /** Why it is not, in words a page can print. */
  lazy val sharedStateWarning: Option[String] =
    if (sharedStateDistributed) None
    else if (env.clusterConfig.mode.clusterActive)
      Some(
        "This cluster is running in leader/worker mode without `security.redis-uri`. Workers write to " +
          "an in-memory copy of the leader's state that is replaced on every sync, so nothing they record " +
          "reaches the node serving this page. Point `security.redis-uri` at a redis to fix it."
      )
    else
      Some(
        "The shared state falls back to the Otoroshi storage backend, which is only shared between nodes " +
          "if that backend is. With `file` or `inmemory` storage each node keeps its own. Point " +
          "`security.redis-uri` at a redis to make it independent of the backend."
      )
  val states: SecurityState         = new SecurityState()

  /** Declared before the bans, because the ban store consults it on every write. */
  val allowlist: AllowlistStore     = new AllowlistStore(s"$keyPrefix:allowlist", sharedState, logger)
  val bans: BanStore                =
    new BanStore(s"$keyPrefix:bans", sharedState, nodeId, logger, allowlist.check(_: IdentityRef))
  val incidents: IncidentCorrelator = new IncidentCorrelator(() => incidentWindow, node = Some(nodeId))
  val ledger: ThreatLedger          = new ThreatLedger(
    s"$keyPrefix:ledger",
    sharedState,
    bans,
    () => ledgerSettings,
    logger,
    // the running total says how much, and nothing about what. The timeline the correlator already
    // keeps for the same identity is the only record of that, so a promoted ban carries it
    evidence = ref => incidents.byKey(ref.key).toSeq.flatMap(_.timeline)
  )
  val fail2ban: Fail2BanCounter     = new Fail2BanCounter(s"$keyPrefix:fail2ban", sharedState, bans, logger)
  val throttles: ThrottleCounters   = new ThrottleCounters(s"$keyPrefix:throttle", sharedState)
  val board: IncidentBoard          =
    new IncidentBoard(keyPrefix, sharedState, nodeId, incidents, bans, allowlist, logger)
  val challenges: ChallengeService  = new ChallengeService(
    sharedState,
    new com.cloud.apim.otoroshi.extensions.waf.reputation.EnvHttpClient(env),
    s"$keyPrefix:challenges",
    logger
  )

  private val alertsEnabled: Boolean =
    configuration.getOptional[Boolean]("security.alerts.enabled").getOrElse(true)

  /** OPS-6: decisions and alerts also emitted as OCSF findings, as their own event type. */
  val ocsfEnabled: Boolean =
    configuration.getOptional[Boolean]("security.events.ocsf").getOrElse(false)

  val alerts: AlertEngine = new AlertEngine(
    prefix = keyPrefix,
    store = sharedState,
    rules = () => states.allAlertRules(),
    sender = new WsAlertSender(env),
    node = nodeId,
    link = () => Try(s"${env.backOfficeUrl}/extensions/cloud-apim/waf/security").toOption,
    emit = alert => {
      CloudApimSecurityAlertEvent(alert).toAnalytics()(using env)
      if (ocsfEnabled)
        CloudApimSecurityOcsfEvent(Ocsf.alert(alert), alert.routeId, alert.routeName, alert.identity.filter(_.kind == IdentityRef.Ip).map(_.value))
          .toAnalytics()(using env)
    },
    logger = logger,
    enabled = () => alertsEnabled,
    after = (delay, value) => org.apache.pekko.pattern.after(delay, env.otoroshiScheduler)(value())
  )
  bans.onIssued = alerts.banned

  /** BEH-4: each route's, source's, api key's and network's usual traffic, learned on this node. */
  val traffic: com.cloud.apim.otoroshi.extensions.waf.traffic.TrafficBaselines =
    new com.cloud.apim.otoroshi.extensions.waf.traffic.TrafficBaselines(
      configuration.getOptional[Int]("security.traffic.max-keys").getOrElse(200000).max(1000)
    )

  /** BEH-1: which objects each consumer touches and what the backend answered, on this node. */
  val objects: com.cloud.apim.otoroshi.extensions.waf.objects.ObjectWatches =
    new com.cloud.apim.otoroshi.extensions.waf.objects.ObjectWatches(
      configuration.getOptional[Int]("security.objects.max-keys").getOrElse(20000).max(100)
    )

  /** API-1: every contract, compiled once per version of it. */
  val apiContracts: com.cloud.apim.otoroshi.extensions.waf.api.ApiContracts =
    new com.cloud.apim.otoroshi.extensions.waf.api.ApiContracts()

  /** API-2, API-3: what traffic the contracts see, counted here and merged across nodes and months. */
  val apiInventory: com.cloud.apim.otoroshi.extensions.waf.api.ApiInventory =
    new com.cloud.apim.otoroshi.extensions.waf.api.ApiInventory(
      s"$keyPrefix:api:inventory",
      nodeId,
      sharedState,
      configuration.getOptional[Int]("security.api.inventory.max-records").getOrElse(20000).max(100)
    )

  /** The contract a route is checked against: the one named, or the one its metadata names. */
  def apiContractOf(named: Option[String], routeMetadata: Map[String, String]): Option[ApiContract] =
    named.filter(_.trim.nonEmpty).orElse(routeMetadata.get(ApiContract.RouteMetadataKey)).flatMap(states.apiContract).filter(_.enabled)

  /** BEH-2: the distinct objects each consumer read per window, cluster-wide. */
  val objectBudgets: com.cloud.apim.otoroshi.extensions.waf.objects.ObjectBudgets =
    new com.cloud.apim.otoroshi.extensions.waf.objects.ObjectBudgets(s"$keyPrefix:objects", sharedState)

  /** BEH-3: failed logins, counted cluster-wide, accounts keyed by an HMAC rather than stored. */
  val logins: com.cloud.apim.otoroshi.extensions.waf.login.LoginCounters =
    new com.cloud.apim.otoroshi.extensions.waf.login.LoginCounters(s"$keyPrefix:login", sharedState, env.otoroshiSecret)

  /** BEH-3: Have I Been Pwned's range API, only ever asked for a five-character hash prefix. */
  val breachedPasswords: com.cloud.apim.otoroshi.extensions.waf.login.BreachedPasswords =
    new com.cloud.apim.otoroshi.extensions.waf.login.BreachedPasswords(prefix =>
      env.Ws
        .url(s"https://api.pwnedpasswords.com/range/$prefix")
        .withHttpHeaders("Add-Padding" -> "true", "User-Agent" -> "otoroshi-cloud-apim-threat-protection")
        .withRequestTimeout(scala.concurrent.duration.Duration(1500, "millis"))
        .get()
        .map(res => Option.when(res.status == 200)(res.body))
        .recover { case _ => None }
    )

  /** OPS-8: the models asked for an opinion on a detected attack. */
  val advising: PatternAdvising = new PatternAdvisors(env)

  /** BEH-7, BEH-8: what each route's requests have in common, the attacks seen in it, and the rules against them. */
  val patterns: PatternEngine = {
    val window = configuration.getOptional[Long]("security.patterns.window-seconds").getOrElse(600L).max(10L) * 1000L
    new PatternEngine(
      prefix = s"$keyPrefix:patterns",
      nodeId = nodeId,
      store = sharedState,
      settings = EngineSettings(
        windowMillis = window,
        historyDays = configuration.getOptional[Int]("security.patterns.history-days").getOrElse(8).max(1),
        maxHistoryKeys = configuration.getOptional[Int]("security.patterns.max-history-keys").getOrElse(500).max(50),
        limits = CollectorLimits(
          maxKeysPerRoute = configuration.getOptional[Int]("security.patterns.max-keys-per-route").getOrElse(2000).max(100),
          maxPublishedKeys = configuration.getOptional[Int]("security.patterns.max-published-keys").getOrElse(300).max(50)
        )
      ),
      advisors = id => states.threatAdvisor(id),
      advising = advising,
      onDetected = detected,
      logger = logger
    )
  }

  /** A detection has no caller of its own, so it is an event and an alert, and opens no incident. */
  private def detected(view: PatternView): Unit = {
    val d      = view.detection
    val active = view.decision.state == PatternDecision.Active
    CloudApimSecurityEvent(
      category = "patterns",
      action = if (active) "rule" else "log",
      outcome = "observed",
      severity = severityOf(d.score),
      identity = ClientIdentity(ip = ""),
      score = d.score,
      tags = Seq("patterns:detected", s"patterns:${view.decision.state}"),
      signals = JsArray(d.reasons.map(_.json)),
      routeId = d.routeId.some,
      routeName = d.routeName.some,
      node = nodeId,
      incidentId = None,
      incidentCount = 0,
      message = s"attack pattern: ${d.label}",
      extra = Json.obj("pattern" -> view.json(System.currentTimeMillis()))
    ).toAnalytics()(using env)
    alerts.pattern(view)
  }

  private val botSettings = BotVerificationSettings(
    enabled = configuration.getOptional[Boolean]("security.bots.verify").getOrElse(true),
    positiveTtl = configuration.getOptional[Long]("security.bots.positive-ttl-seconds").getOrElse(21600L).seconds,
    negativeTtl = configuration.getOptional[Long]("security.bots.negative-ttl-seconds").getOrElse(900L).seconds
  )

  val botVerifier: BotVerifier = new BotVerifier(() => botSettings, logger)

  def botPolicy(id: Option[String]): Option[BotPolicy] =
    id.flatMap(states.botPolicy).orElse(states.allBotPolicies().headOption).filter(_.enabled)

  def honeypotPolicy(id: Option[String]): Option[HoneypotPolicy] =
    id.flatMap(states.honeypotPolicy).orElse(states.allHoneypotPolicies().headOption).filter(_.enabled)

  def challengeProvider(id: Option[String]): Option[ChallengeProvider] =
    id.flatMap(states.challengeProvider).filter(_.usable)

  /** The signing secret for clearance cookies, falling back to the gateway's own. */
  def challengeSecret(provider: ChallengeProvider): String = provider.secretOr(env.otoroshiSecret)

  private val relaySettings: RelaySettings = RelaySettings(
    correlate = configuration.getOptional[Boolean]("security.relay.correlate-waf-events").getOrElse(true),
    // off by default: when the threat response plugin is on the route it already charges the
    // ledger for what it enforced, and charging again from the event would double-count the same
    // detection. Turn this on for routes that run the waf without the response plugin.
    feedLedgerOnBlock = configuration.getOptional[Boolean]("security.ledger.feed-waf-blocks").getOrElse(false),
    feedLedgerOnMonitored = configuration.getOptional[Boolean]("security.ledger.feed-waf-monitored").getOrElse(false),
    weight = configuration.getOptional[Int]("security.ledger.waf-weight").getOrElse(25)
  )

  private var ticks    = 0L
  private val ticker   = new AtomicReference[Option[Cancellable]](None)
  private val relay    = new AtomicReference[Option[org.apache.pekko.actor.ActorRef]](None)
  private val basePath = "/extensions/cloud-apim/extensions/waf/security"

  // -----------------------------------------------------------------------------------------------
  // lifecycle
  // -----------------------------------------------------------------------------------------------

  def start(): Unit = {
    if (enabled) {
      // the allowlist first, and only then the bans: a node that starts issuing bans before it
      // knows who it must not ban would ban them
      allowlist.refresh().flatMap(_ => bans.refresh())
      ticker.set(Some(env.otoroshiScheduler.scheduleWithFixedDelay(tickInterval, tickInterval)(() => tick())))
      startRelay()
      logger.info(
        s"the security fabric is enabled on node $nodeId " +
        s"(bans refresh every ${tickInterval.toSeconds}s, ledger window ${ledgerSettings.window.toMinutes}m, " +
        s"shared state on ${distributedRedisUri.map(_ => "a dedicated redis").getOrElse("otoroshi storage")})"
      )
    }
  }

  def stop(): Unit = {
    ticker.getAndSet(None).foreach(_.cancel())
    relay.getAndSet(None).foreach { actor =>
      env.analyticsActorSystem.eventStream.unsubscribe(actor)
      env.analyticsActorSystem.stop(actor)
    }
  }

  private def startRelay(): Unit = {
    given Env = env
    if (!env.useEventStreamForScriptEvents) {
      logger.warn(
        "'otoroshi.options.useEventStreamForScriptEvents' is off, so waf detections cannot feed the security fabric"
      )
    } else {
      val actor = env.analyticsActorSystem.actorOf(SecurityEventRelay.props(this, () => relaySettings, logger))
      env.analyticsActorSystem.eventStream.subscribe(actor, classOf[otoroshi.events.AnalyticEvent])
      relay.set(Some(actor))
    }
  }

  /**
   * A waf detection observed after the fact.
   *
   * One it did not enforce is always correlated — an incident is just a count and costs nothing. A
   * block it enforced is not: the WAF plugin records that itself, incident included. Charged to the
   * ledger only when asked, because the in-request plugin may already have charged for the same
   * detection.
   */
  def onWafDetection(event: JsValue, settings: RelaySettings): Unit = {
    val hasBlock = (event \ "block").asOpt[JsObject].isDefined
    val enforced = hasBlock && (event \ "blocking").asOpt[Boolean].getOrElse(false)
    if (hasBlock || (settings.feedLedgerOnMonitored && WafDetectionRelay.detected(event))) {
      WafDetectionRelay.clientIp(event).foreach { ip =>
        val identity = ClientIdentity(ip = ip)
        val ref      = identity.primary
        val message  = WafDetectionRelay.message(event, enforced)
        if (settings.correlate && !enforced) {
          val (routeId, routeName) = WafDetectionRelay.route(event)
          incidents.record(
            ref = ref,
            category = "waf",
            score = settings.weight,
            tags = Seq("waf:match"),
            action = "log",
            message = message,
            enforced = false,
            routeId = routeId,
            routeName = routeName
          )
        }
        val shouldCharge = (enforced && settings.feedLedgerOnBlock) || (!enforced && settings.feedLedgerOnMonitored)
        if (shouldCharge) ledger.record(ref, settings.weight, message, Seq("waf:match"))
      }
    }
  }

  def syncStates(): Future[Unit] = {
    given Env = env
    for {
      policies   <- datastores.threatPolicyDatastore.findAllAndFillSecrets()
      challenges <- datastores.challengeProviderDatastore.findAllAndFillSecrets()
      bots       <- datastores.botPolicyDatastore.findAllAndFillSecrets()
      honeypots  <- datastores.honeypotPolicyDatastore.findAllAndFillSecrets()
      alertRules <- datastores.alertRuleDatastore.findAllAndFillSecrets()
      scanners   <- datastores.malwareScannerDatastore.findAllAndFillSecrets()
      contracts  <- datastores.apiContractDatastore.findAllAndFillSecrets()
      advisors   <- datastores.threatAdvisorDatastore.findAllAndFillSecrets()
    } yield {
      states.updateAlertRules(alertRules)
      states.updateMalwareScanners(scanners)
      states.updateThreatAdvisors(advisors)
      states.updateApiContracts(contracts)
      apiContracts.warm(contracts)
      states.updateThreatPolicies(policies)
      states.updateChallengeProviders(challenges)
      states.updateBotPolicies(bots)
      states.updateHoneypotPolicies(honeypots)
      ()
    }
  }

  def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = Seq(
    AdminExtensionEntity(ThreatPolicy.resource(env, datastores, states)),
    AdminExtensionEntity(ChallengeProvider.resource(env, datastores, states)),
    AdminExtensionEntity(BotPolicy.resource(env, datastores, states)),
    AdminExtensionEntity(HoneypotPolicy.resource(env, datastores, states)),
    AdminExtensionEntity(AlertRule.resource(env, datastores, states)),
    AdminExtensionEntity(MalwareScanner.resource(env, datastores, states)),
    AdminExtensionEntity(ApiContract.resource(env, datastores, states)),
    AdminExtensionEntity(ThreatAdvisor.resource(env, datastores, states))
  )

  private def tick(): Unit = {
    Try {
      allowlist.refresh()
      bans.refresh()
      incidents.evict()
      // a key nobody sent anything on for an hour has nothing left worth learning
      traffic.sweep(System.currentTimeMillis(), 3600L * 1000L)
      objects.sweep(System.currentTimeMillis(), 3600L * 1000L)
      patterns.tick()
      // publishing after evicting, so a node never shares what it has already dropped
      board.publish()
      ticks += 1
      // what the contracts saw, every half minute: months of it are read, so seconds do not matter
      if (ticks % 3 == 0) apiInventory.publish()(using env.otoroshiExecutionContext).failed.foreach(e => logger.error("could not publish the API inventory", e))(using env.otoroshiExecutionContext)
      // the state hash only grows, and nothing else prunes it — but it is a slow leak, not a hot
      // one, so once every few minutes is plenty
      if (ticks % SecurityModule.pruneEvery == 0) board.pruneStates()
    } match {
      case scala.util.Failure(err) => logger.error("security tick failed", err)
      case _                       => ()
    }
  }

  // -----------------------------------------------------------------------------------------------
  // used by the plugins and the event relay
  // -----------------------------------------------------------------------------------------------

  def policy(id: String): Option[ThreatPolicy] = states.threatPolicy(id).filter(_.enabled)

  /** Falls back to a permissive built-in policy so the plugins work before anything is configured. */
  def policyOrDefault(id: Option[String]): ThreatPolicy =
    id.flatMap(policy).getOrElse(SecurityModule.builtinPolicy)

  /**
   * The single place an outcome is recorded: correlate, emit the normalised event, and charge the
   * ledger. Everything that decides something calls this rather than emitting its own event.
   */
  def record(
      category: String,
      identity: ClientIdentity,
      decision: ThreatDecision,
      tags: Seq[String],
      signals: JsValue,
      routeId: Option[String],
      routeName: Option[String],
      message: String,
      ledgerWeight: Int = 0
  ): Incident = {
    val ref      = identity.refs.headOption.getOrElse(IdentityRef(IdentityRef.Ip, identity.ip))
    val incident = incidents.record(
      ref = ref,
      category = category,
      score = decision.score,
      tags = tags,
      action = decision.action.name,
      message = message,
      enforced = decision.enforced,
      routeId = routeId,
      routeName = routeName
    )
    val event = CloudApimSecurityEvent(
      category = category,
      action = decision.action.name,
      outcome = if (decision.enforced) "blocked" else "observed",
      severity = severityOf(decision.score),
      identity = identity,
      score = decision.score,
      tags = tags,
      signals = signals,
      routeId = routeId,
      routeName = routeName,
      node = nodeId,
      incidentId = Some(incident.id),
      incidentCount = incident.count,
      message = message,
      extra = Json.obj("decision" -> decision.json)
    )
    event.toAnalytics()(using env)
    if (ocsfEnabled)
      CloudApimSecurityOcsfEvent(
        Ocsf.decision(
          uid = event.`@id`,
          time = System.currentTimeMillis(),
          category = category,
          action = decision.action.name,
          enforced = decision.enforced,
          severity = severityOf(decision.score),
          identity = identity,
          score = decision.score,
          tags = tags,
          signals = signals,
          routeId = routeId,
          routeName = routeName,
          incidentId = Some(incident.id),
          message = message,
          node = nodeId
        ),
        routeId,
        routeName,
        Some(identity.ip)
      ).toAnalytics()(using env)
    if (ledgerWeight > 0) ledger.recordAll(identity, ledgerWeight, message, tags)
    alerts.decision(incident, category, decision.enforced, routeId, routeName)
    incident
  }

  private def severityOf(score: Int): Int =
    if (score >= 90) 4 else if (score >= 70) 3 else if (score >= 40) 2 else 1

  // -----------------------------------------------------------------------------------------------
  // backoffice routes
  // -----------------------------------------------------------------------------------------------

  def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_scanner_test",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleScannerTest)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_api_report",
      wantsBody = false,
      handle = (_, request, user, _) => handleApiReport(request, Reader.of(user)(using env))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_contract_check",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleContractCheck(Reader.of(user)(using env), _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_contract_fetch",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleContractFetch)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_alert_test",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleAlertTest)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_status",
      wantsBody = false,
      handle = (_, _, user, _) => Results.Ok(status(Reader.of(user)(using env))).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_posture",
      wantsBody = false,
      handle = (_, _, user, _) =>
        Results.Ok(com.cloud.apim.otoroshi.extensions.waf.analytics.PostureReport.jsonOf(Reader.of(user)(using env).reads)(using env)).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_bot_catalog",
      wantsBody = false,
      handle = (_, _, _, _) => Results.Ok(com.cloud.apim.otoroshi.extensions.waf.bots.BotCatalog.json).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_robots_txt",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleRobots(Reader.of(user)(using env), _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_challenge_presets",
      wantsBody = false,
      handle = (_, _, _, _) => Results.Ok(ChallengePresets.json).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_challenge_from_preset",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleChallengePreset)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_bans",
      wantsBody = false,
      handle = (_, _, user, _) => Results.Ok(Json.obj("bans" -> JsArray(bansFor(Reader.of(user)(using env))))).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_incidents",
      wantsBody = false,
      handle = (_, _, user, _) =>
        incidentsFor(Reader.of(user)(using env)).map(all => Results.Ok(Json.obj("incidents" -> JsArray(all)))).recover {
          case err: Throwable =>
            logger.error("could not read the incident board", err)
            Results.Ok(Json.obj("incidents" -> JsArray(Seq.empty), "error" -> err.getMessage))
        }
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_incident_state",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleIncidentState(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_patterns",
      wantsBody = false,
      handle = (_, _, user, _) =>
        patterns.jsonOf(patternsFor(Reader.of(user)(using env))).map { all =>
          Results.Ok(Json.obj("patterns" -> all, "status" -> patterns.status, "warning" -> sharedStateWarning, "llm_extension" -> PatternAdvisors.available))
        }
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_pattern_decide",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handlePatternDecide(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_pattern_ask",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handlePatternAsk)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_advisor_test",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleAdvisorTest)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_advisor_targets",
      wantsBody = false,
      handle = (_, _, user, _) => handleAdvisorTargets(user)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_allowlist",
      wantsBody = false,
      handle = (_, _, _, _) => Results.Ok(Json.obj("entries" -> JsArray(allowlist.all.map(_.json)))).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_allow",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleAllow(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_disallow",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleDisallow(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_ban",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleBan(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_extend",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleExtend(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_unban",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleUnban(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_ledger",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleLedger(user, _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_simulate",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleSimulate(Reader.of(user)(using env), _))
    )
  )

  /** The callers held on the gateway, as far as the routes of the reader know them. */
  private def bansFor(reader: Reader): Seq[JsValue] =
    if (reader.all) bans.all.map(_.json)
    else bans.all.filter(b => SeenOnRoutes.onRoutes(b.timeline, reader.routeIds).nonEmpty).map(SeenOnRoutes.banJson(_, reader.routeIds))

  private def incidentsFor(reader: Reader): Future[Seq[JsValue]] = board.all().map { views =>
    if (reader.all) views.map(_.json)
    else
      views
        .filter(v => SeenOnRoutes.touches(v.incident, reader.routeIds, reader.routeKeys))
        .map(SeenOnRoutes.incidentJson(_, reader.routeIds, reader.routeKeys))
  }

  private def patternsFor(reader: Reader) = patterns.all.filter(v => reader.readsRoute(Some(v.detection.routeId)))

  def status(reader: Reader): JsValue = Json.obj(
    "node"      -> nodeId,
    "enabled"   -> enabled,
    "bans"      -> bans.status,
    "allowlist" -> allowlist.status,
    "shared_state" -> Json.obj(
      "dedicated_redis" -> distributedRedisUri.isDefined,
      "distributed"     -> sharedStateDistributed,
      // the page prints this verbatim rather than inferring "empty means nothing happened"
      "warning"         -> sharedStateWarning
    ),
    "incidents" -> (board.status.as[JsObject] ++ Json.obj("window_seconds" -> incidentWindow.toSeconds)),
    "ledger"    -> Json.obj(
      "enabled"              -> ledgerSettings.enabled,
      "window_seconds"       -> ledgerSettings.window.toSeconds,
      "ban_threshold"        -> ledgerSettings.banThreshold,
      "ban_duration_seconds" -> ledgerSettings.banDuration.toSeconds
    ),
    "policies"  -> JsArray(states.allThreatPolicies().filter(reader.reads).map(p => Json.obj("id" -> p.id, "name" -> p.name, "dry_run" -> p.dryRun))),
    "tarpit"    -> tarpit.status,
    "patterns"  -> patterns.status,
    "alerts"    -> Json.obj(
      "enabled" -> alertsEnabled,
      "ocsf"    -> ocsfEnabled,
      "rules"   -> states.allAlertRules().count(_.enabled)
    )
  )

  private def refFrom(json: JsValue, held: => Seq[IdentityRef] = Seq.empty): Either[String, IdentityRef] =
    IdentityRef.named(json, held).getOrElse(Left("no identity provided"))

  /**
   * Sends a test alert through a rule's channel: the rule as it is being edited, or a saved one by
   * id. The answer is what the channel said, so a wrong url or a refused token shows up here rather
   * than on the day of the first attack.
   */
  private def handleAlertTest(body: JsValue): Future[Result] = {
    // a channel that sends nothing has no use for its secrets
    def sent(r: AlertRule): JsValue = if (r.channel.kind == "event" || r.channel.endpoint.isEmpty) JsNull else r.channel.json
    def test(r: AlertRule, alert: SecurityAlert, secrets: Boolean): Future[Result] =
      alerts.send(r, alert).map { delivery =>
        val said =
          if (!secrets) delivery
          else if (delivery.status == 0) delivery.copy(body = s"could not reach the channel (why is $notShown)")
          else delivery.copy(body = notShown)
        Results.Ok(Json.obj("done" -> (delivery.ok || r.channel.kind == "event"), "channel" -> r.channel.kind, "delivery" -> said.json))
      }
    (body \ "rule").asOpt[JsObject].flatMap(json => AlertRule.format.reads(json).asOpt) match {
      case Some(edited) =>
        withSavedSecrets(edited, AlertRule.format, datastores.alertRuleDatastore)(sent) { (r, secrets) =>
          test(r, alerts.testAlert(edited), secrets)
        }
      case None         =>
        (body \ "id").asOpt[String].flatMap(states.alertRule) match {
          case None    => Results.Ok(Json.obj("done" -> false, "error" -> "no rule to test")).vfuture
          case Some(r) => test(r, alerts.testAlert(r), secrets = false)
        }
    }
  }

  // what an answer or an error says of a test that carried secrets
  private val notShown = "not shown, as it may quote a secret of the vault"

  /**
   * Runs the test of an entity being edited, with what its vault references stand for.
   *
   * A form holds the references, and one that is only typed is never read: a test would be a way to have any
   * secret of the vault sent to an address of one's own, without saving anything. So they are read when
   * all of what the test sends, and where, is as it is saved: it sends then nothing the gateway does not
   * already send there. `f` is told when it is given secrets, since what comes back may quote them.
   */
  private def withSavedSecrets[A <: EntityLocationSupport](edited: A, format: Format[A], store: BasicStore[A])(sent: A => JsValue)(
      f: (A, Boolean) => Future[Result]
  ): Future[Result] = {
    given Env = env
    if (!sent(edited).stringify.contains("${vault://")) f(edited, false)
    else
      store.findById(edited.theId).flatMap {
        case Some(saved) if sent(saved) == sent(edited) => saved.fillSecrets(format).flatMap(filled => f(filled, true))
        case _                                          =>
          Results.Ok(Json.obj("done" -> false, "error" -> "a vault reference is only read once it is saved: save, then test again")).vfuture
      }
  }

  /**
   * Checks a malware scanner end to end: the EICAR test file must come back infected, and a plain
   * text file clean. A scanner that answers "clean" to EICAR is reachable and useless, which is
   * exactly what checking only the connection would miss.
   */
  private def handleScannerTest(body: JsValue): Future[Result] = {
    import com.cloud.apim.otoroshi.extensions.waf.upload.{MalwareScanners, ScanVerdict}
    def verdictJson(v: ScanVerdict, secrets: Boolean): JsValue = v match {
      case ScanVerdict.Clean            => Json.obj("verdict" -> "clean")
      case ScanVerdict.Infected(threat) => Json.obj("verdict" -> "infected", "threat" -> (if (secrets) notShown else threat))
      case ScanVerdict.Failed(reason)   => Json.obj("verdict" -> "failed", "reason" -> (if (secrets) notShown else reason))
    }
    def scanBytes(s: MalwareScanner, bytes: org.apache.pekko.util.ByteString): Future[ScanVerdict] = {
      val path = java.nio.file.Files.createTempFile("cloud-apim-scanner-test-", ".bin")
      java.nio.file.Files.write(path, bytes.toArray)
      s.client(using env.otoroshiActorSystem)
        .scan(path)
        .recover { case e => ScanVerdict.failure(e) }
        .andThen { case _ => java.nio.file.Files.deleteIfExists(path) }
    }
    def test(s: MalwareScanner, secrets: Boolean): Future[Result] =
      for {
        eicar <- scanBytes(s, MalwareScanners.eicar)
        clean <- scanBytes(s, org.apache.pekko.util.ByteString("nothing to see here\n"))
      } yield {
        val works = eicar.isInstanceOf[ScanVerdict.Infected] && clean == ScanVerdict.Clean
        Results.Ok(Json.obj("done" -> works, "eicar" -> verdictJson(eicar, secrets), "clean" -> verdictJson(clean, secrets)))
      }
    (body \ "scanner").asOpt[JsObject].flatMap(json => MalwareScanner.format.reads(json).asOpt) match {
      case Some(edited) =>
        withSavedSecrets(edited, MalwareScanner.format, datastores.malwareScannerDatastore)(s =>
          Json.obj("type" -> s.kind, "host" -> s.host, "port" -> s.port, "service" -> s.service, "icap_mode" -> s.icapMode)
        )(test)
      case None         =>
        (body \ "id").asOpt[String].flatMap(states.malwareScanner) match {
          case None    => Results.Ok(Json.obj("done" -> false, "error" -> "no scanner to test")).vfuture
          case Some(s) => test(s, secrets = false)
        }
    }
  }

  /**
   * Compiles a contract, the one given or a stored one, and says what it declares: the operations a
   * request is checked against, the base path, and what could not be compiled.
   */
  private def handleContractCheck(reader: Reader, body: JsValue): Future[Result] = {
    import com.cloud.apim.otoroshi.extensions.waf.api.ContractCompiler
    val contract = (body \ "spec").asOpt[String].map(spec => (spec, (body \ "base_path").asOpt[String].getOrElse("")))
      .orElse((body \ "id").asOpt[String].flatMap(states.apiContract).filter(reader.reads).map(c => (c.spec, c.basePath)))
    contract match {
      case None                     => Results.Ok(Json.obj("done" -> false, "error" -> "no contract to check")).vfuture
      case Some((spec, basePath)) =>
        Future {
          ContractCompiler.compile(spec, basePath) match {
            case Left(error)     => Results.Ok(Json.obj("done" -> false, "error" -> error))
            case Right(compiled) => Results.Ok(Json.obj("done" -> true) ++ compiled.summary.as[JsObject])
          }
        }(using env.otoroshiExecutionContext)
    }
  }

  /**
   * The API reports of a set of routes, every route when none is named: inventory, shadow and zombie
   * endpoints, drift, and the auth posture matrix (API-2, API-3, API-4). A route the reader may not
   * read is left out, asked for or not.
   */
  def handleApiReport(request: play.api.mvc.RequestHeader, reader: Reader): Future[Result] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Env              = env
    val routeIds   = request.getQueryString("route_ids").toSeq.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty).toSet
    val zombieDays = request.getQueryString("zombie_days").flatMap(_.toIntOption).filter(_ > 0).getOrElse(90)
    // what this node saw is published first, so a report asked right after traffic includes it
    apiInventory.publish().recover { case _ => 0 }.flatMap(_ =>
      com.cloud.apim.otoroshi.extensions.waf.api.ApiReport.json(this, reader.narrow(routeIds), zombieDays).map(Results.Ok(_))
    )
  }

  /** API-4 for a CI: the same report, asked with an admin api key, about the routes its rights let it read. */
  def adminApiRoutes(): Seq[AdminExtensionAdminApiRoute] = Seq(
    AdminExtensionAdminApiRoute(
      method = "GET",
      path = "/api/extensions/cloud-apim/waf/api/_report",
      wantsBody = false,
      handle = (_, req, apikey, _) =>
        handleApiReport(
          req,
          Reader.of(new otoroshi.actions.ApiActionContextCapable {
            override def apiKey: otoroshi.models.ApiKey       = apikey
            override def request: play.api.mvc.RequestHeader = req
          })(using env)
        )
    )
  )

  /** Brings a contract's text in from where it is published, once, for the operator to store. */
  private def handleContractFetch(body: JsValue): Future[Result] = {
    given ExecutionContext = env.otoroshiExecutionContext
    (body \ "url").asOpt[String].map(_.trim).filter(u => u.startsWith("https://") || u.startsWith("http://")) match {
      case None      => Results.Ok(Json.obj("done" -> false, "error" -> "an http or https url is needed")).vfuture
      case Some(url) =>
        env.Ws
          .url(url)
          .withRequestTimeout(scala.concurrent.duration.Duration(15, "seconds"))
          .withFollowRedirects(true)
          .get()
          .map { response =>
            if (response.status != 200) Results.Ok(Json.obj("done" -> false, "error" -> s"$url answered ${response.status}"))
            else if (response.bodyAsBytes.size > 5 * 1024 * 1024) Results.Ok(Json.obj("done" -> false, "error" -> "the contract is over 5 MB"))
            else Results.Ok(Json.obj("done" -> true, "spec" -> response.bodyAsBytes.utf8String))
          }
          .recover { case e => Results.Ok(Json.obj("done" -> false, "error" -> s"$url could not be fetched: ${e.getMessage}")) }
    }
  }

  private def handleRobots(reader: Reader, body: JsValue): Future[Result] = {
    botPolicy((body \ "policy").asOpt[String]).filter(reader.reads) match {
      case None         => Results.Ok(Json.obj("done" -> false, "error" -> "no bot policy")).vfuture
      case Some(policy) =>
        Results.Ok(Json.obj("done" -> true, "robots_txt" -> policy.robotsTxt, "llms_txt" -> policy.llmsTxt)).vfuture
    }
  }

  private def handleChallengePreset(body: JsValue): Future[Result] = {
    (body \ "preset").asOpt[String].flatMap(ChallengePresets.find) match {
      case None         => Results.Ok(Json.obj("done" -> false, "error" -> "unknown preset")).vfuture
      case Some(preset) =>
        val provider = ChallengePresets.apply(preset, IdGenerator.namedId("challenge-provider", env))
        Results.Ok(Json.obj("done" -> true, "provider" -> provider.json)).vfuture
    }
  }

  /** Who is doing this, for the ban entry and the audit trail. */
  private def operatorOf(user: Option[BackOfficeUser]): String =
    user.map(u => u.email).filter(_.nonEmpty).getOrElse("admin api")

  private def audit(
      user: Option[BackOfficeUser],
      action: String,
      ref: Option[IdentityRef],
      detail: JsObject
  ): Unit = {
    given Env = env
    CloudApimWafSecurityAudit(user, action, ref, detail).toAnalytics()
  }

  private def handleBan(user: Option[BackOfficeUser], body: JsValue): Future[Result] = refFrom(body) match {
    case Left(error) => Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
    case Right(ref)  =>
      val duration = (body \ "duration_seconds").asOpt[Long].getOrElse(3600L).max(1L).seconds
      val reason   = (body \ "reason").asOpt[String].getOrElse("banned from the admin api")
      // an operator banning from an incident row has the evidence in front of them; dropping it
      // here would produce the one kind of ban nobody can later justify
      val timeline = incidents.byKey(ref.key).toSeq.flatMap(_.timeline)
      bans.ban(ref, duration, reason, Seq("manual"), timeline = timeline, issuedBy = operatorOf(user).some).map { outcome =>
        audit(
          user,
          if (outcome.issued) "ban" else "ban-refused",
          ref.some,
          Json.obj("duration_seconds" -> duration.toSeconds, "reason" -> reason)
        )
        Results.Ok(outcome.json)
      }
  }

  private def handleExtend(user: Option[BackOfficeUser], body: JsValue): Future[Result] = refFrom(body, bans.all.map(_.ref)) match {
    case Left(error) => Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
    case Right(ref)  =>
      val duration = (body \ "duration_seconds").asOpt[Long].getOrElse(3600L).max(1L).seconds
      bans.extend(ref, duration, operatorOf(user)).map {
        case None        =>
          Results.Ok(Json.obj("done" -> false, "error" -> "there is no live ban on this identity to extend"))
        case Some(entry) =>
          audit(user, "extend", ref.some, Json.obj("duration_seconds" -> duration.toSeconds, "until" -> entry.until))
          Results.Ok(Json.obj("done" -> true, "ban" -> entry.json))
      }
  }

  private def handleUnban(user: Option[BackOfficeUser], body: JsValue): Future[Result] = {
    if ((body \ "all").asOpt[Boolean].contains(true)) {
      bans.unbanAll().map { n =>
        audit(user, "unban-all", None, Json.obj("removed" -> n))
        Results.Ok(Json.obj("done" -> true, "removed" -> n))
      }
    } else {
      refFrom(body, bans.all.map(_.ref)) match {
        case Left(error) => Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
        case Right(ref)  =>
          bans.unban(ref).map { ok =>
            audit(user, "unban", ref.some, Json.obj())
            Results.Ok(Json.obj("done" -> ok, "ref" -> ref.json))
          }
      }
    }
  }

  /**
   * Allowlists an identity and, unless told otherwise, lifts whatever is currently held against it.
   *
   * Doing both is the point. Allowlisting alone leaves the caller banned until the current ban
   * lapses, and unbanning alone leaves the ledger free to re-ban them within the window — either
   * half on its own looks like the feature is broken.
   */
  private def handleAllow(user: Option[BackOfficeUser], body: JsValue): Future[Result] = refFrom(body) match {
    case Left(error) => Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
    case Right(ref)  =>
      val reason  = (body \ "reason").asOpt[String].map(_.trim).filter(_.nonEmpty).getOrElse("allowlisted by an operator")
      val until   = (body \ "duration_seconds").asOpt[Long].filter(_ > 0L).map(s => System.currentTimeMillis() + s * 1000L)
      val release = (body \ "unban").asOpt[Boolean].getOrElse(true)
      for {
        entry <- allowlist.allow(ref, reason, operatorOf(user), until)
        _     <- if (release) bans.unban(ref).map(_ => ()) else ().vfuture
        _     <- if (release) ledger.forget(ref).map(_ => ()) else ().vfuture
      } yield {
        audit(user, "allowlist", ref.some, Json.obj("reason" -> reason, "until" -> until, "released" -> release))
        Results.Ok(Json.obj("done" -> true, "entry" -> entry.json, "released" -> release))
      }
  }

  private def handleDisallow(user: Option[BackOfficeUser], body: JsValue): Future[Result] = refFrom(body, allowlist.all.map(_.ref)) match {
    case Left(error) => Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
    case Right(ref)  =>
      allowlist.remove(ref).map { ok =>
        audit(user, "allowlist-remove", ref.some, Json.obj())
        Results.Ok(Json.obj("done" -> ok, "ref" -> ref.json))
      }
  }

  private def handleIncidentState(user: Option[BackOfficeUser], body: JsValue): Future[Result] = {
    val key = (body \ "key").asOpt[String].map(_.trim).filter(_.nonEmpty)
    (key, (body \ "state").asOpt[String].flatMap(IncidentState.parse)) match {
      case (None, _)                => Results.Ok(Json.obj("done" -> false, "error" -> "no incident key")).vfuture
      case (_, None)                =>
        Results
          .Ok(Json.obj("done" -> false, "error" -> s"state must be one of ${IncidentState.settable.mkString(", ")}"))
          .vfuture
      case (Some(k), Some(state))   =>
        val note = (body \ "note").asOpt[String]
        board.setState(k, state, operatorOf(user), note).map { entry =>
          audit(user, s"incident-$state", IdentityRef.parse(k), Json.obj("note" -> entry.note))
          Results.Ok(Json.obj("done" -> true, "workflow" -> entry.json))
        }
    }
  }

  /** Approves, extends, stops or dismisses a detected attack pattern, for the backoffice and the studio alike. */
  def decidePattern(user: Option[BackOfficeUser], id: String, body: JsValue, detail: JsObject = Json.obj()): Future[Either[String, PatternView]] = {
    val action = (body \ "action").asOpt[String].map(_.trim.toLowerCase).getOrElse("")
    val ttl    = (body \ "duration_seconds").asOpt[Long].filter(_ > 0L)
    val note   = (body \ "note").asOpt[String].map(_.trim.take(500)).filter(_.nonEmpty)
    patterns.decide(id, action, operatorOf(user), ttl, note).map { outcome =>
      outcome.foreach { view =>
        audit(
          user,
          s"pattern-$action",
          None,
          Json.obj(
            "pattern_id" -> view.id,
            "route_id"   -> view.detection.routeId,
            "pattern"    -> view.detection.pattern.json,
            "rule"       -> view.detection.rule.map(_.pattern.json),
            "until"      -> view.decision.until,
            "note"       -> note
          ) ++ detail
        )
      }
      outcome
    }
  }

  private def patternResult(outcome: Either[String, PatternView]): Result = outcome match {
    case Left(error) => Results.Ok(Json.obj("done" -> false, "error" -> error))
    case Right(view) => Results.Ok(Json.obj("done" -> true, "pattern" -> view.json(System.currentTimeMillis())))
  }

  private def handlePatternDecide(user: Option[BackOfficeUser], body: JsValue): Future[Result] =
    (body \ "id").asOpt[String] match {
      case None     => Results.Ok(Json.obj("done" -> false, "error" -> "no pattern id")).vfuture
      case Some(id) => decidePattern(user, id, body).map(patternResult)
    }

  private def handlePatternAsk(body: JsValue): Future[Result] =
    (body \ "id").asOpt[String] match {
      case None     => Results.Ok(Json.obj("done" -> false, "error" -> "no pattern id")).vfuture
      case Some(id) => patterns.ask(id, (body \ "advisor").asOpt[String].filter(_.nonEmpty)).map(patternResult)
    }

  /**
   * Asks an advisor about an attack made up for the occasion, the advisor as it is being edited or a
   * saved one. A model that answers and finds nothing wrong with it is wired and of no use, which the
   * answer shows.
   */
  private def handleAdvisorTest(body: JsValue): Future[Result] = {
    val advisor = (body \ "advisor").asOpt[JsObject].flatMap(json => ThreatAdvisor.format.reads(json).asOpt)
      .orElse((body \ "id").asOpt[String].flatMap(states.threatAdvisor))
    advisor match {
      case None    => Results.Ok(Json.obj("done" -> false, "error" -> "no advisor to test")).vfuture
      case Some(a) =>
        advising.ask(a, PatternSamples.scan(System.currentTimeMillis())).map { advice =>
          Results.Ok(Json.obj("done" -> (advice.error.isEmpty && advice.confirmed), "advice" -> advice.json, "error" -> advice.error))
        }
    }
  }

  /**
   * The decision models and the LLM providers of the LLM extension an advisor can name, as far as this
   * user may see them, read through Otoroshi's own registry of resources: nothing when it is not there.
   */
  private def handleAdvisorTargets(user: Option[BackOfficeUser]): Future[Result] = {
    given Env = env
    def named(plural: String): Future[JsArray] =
      env.allResources.resources.find(r => r.group == "ai-gateway.extensions.cloud-apim.com" && r.pluralName == plural) match {
        case None    => JsArray().vfuture
        case Some(r) =>
          r.access.findAll(r.version.name).map { all =>
            JsArray(
              all
                .filter { e =>
                  val location = EntityLocation.readFromKey(e)
                  user.exists(_.rights.canReadTeams(location.tenant, location.teams))
                }
                .map(e => Json.obj("id" -> (e \ "id").asOpt[String], "name" -> (e \ "name").asOpt[String]))
            )
          }
      }
    for {
      models    <- named("decision-models")
      providers <- named("providers")
    } yield Results.Ok(Json.obj("available" -> PatternAdvisors.available, "decision_models" -> models, "providers" -> providers))
  }

  // a score is what a caller did on every route: reading one and forgetting one are a super admin's
  private def handleLedger(user: Option[BackOfficeUser], body: JsValue): Future[Result] = IdentityRef.named(body) match {
    case Some(_) if (body \ "forget").asOpt[Boolean].contains(true) && !user.exists(_.rights.superAdmin(using env)) =>
      Results.Forbidden(Json.obj("error" -> "forbidden", "error_description" -> "this action requires a super admin")).vfuture
    case Some(Left(error)) =>
      Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
    case Some(Right(ref)) if (body \ "forget").asOpt[Boolean].contains(true) =>
      ledger.forget(ref).map(ok => Results.Ok(Json.obj("done" -> ok)))
    case Some(Right(ref)) =>
      ledger.scoreOf(ref).map(score => Results.Ok(Json.obj("done" -> true, "ref" -> ref.json, "score" -> score)))
    case None      =>
      ledger.top((body \ "limit").asOpt[Int].getOrElse(50)).map(t => Results.Ok(Json.obj("done" -> true, "top" -> JsArray(t))))
  }

  /** Answers "what would this policy do at this score", without any traffic. */
  private def handleSimulate(reader: Reader, body: JsValue): Future[Result] = {
    val score  = (body \ "score").asOpt[Int].getOrElse(0)
    val policy = policyOrDefault((body \ "policy").asOpt[String].filter(id => states.threatPolicy(id).forall(reader.reads)))
    val tier   = policy.tierFor(score)
    Results
      .Ok(
        Json.obj(
          "done"    -> true,
          "policy"  -> Json.obj("id" -> policy.id, "name" -> policy.name, "dry_run" -> policy.dryRun),
          "score"   -> score,
          "tier"    -> tier.map(_._1),
          "action"  -> tier.map(_._2.resolvedAction.name).getOrElse(ThreatAction.Allow.name),
          "enforced" -> (!policy.dryRun && tier.exists(_._2.resolvedAction.denies))
        )
      )
      .vfuture
  }

  private def withJsonBody(body: Option[Source[ByteString, ?]])(f: JsValue => Future[Result]): Future[Result] = {
    (body match {
      case None         => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(source) =>
        source.runFold(ByteString.empty)(_ ++ _).flatMap { raw =>
          Try(Json.parse(raw.utf8String)).toOption match {
            case None       => Results.Ok(Json.obj("done" -> false, "error" -> "invalid json body")).vfuture
            case Some(json) => f(json)
          }
        }
    }).recover { case err: Throwable =>
      logger.error("security backoffice call failed", err)
      Results.Ok(Json.obj("done" -> false, "error" -> err.getMessage))
    }
  }
}

object SecurityModule {

  /** Ticks between two prunes of the incident-state hash. At the default tick, every five minutes. */
  val pruneEvery: Int = 30

  /** Used when a plugin references no policy: observe and record, never enforce. */
  val builtinPolicy: ThreatPolicy = ThreatPolicy(
    id = "builtin",
    name = "Built-in (dry run)",
    description = "Records what it would have done. Create a ThreatPolicy to enforce anything.",
    dryRun = true
  )
}
