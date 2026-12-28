package com.cloud.apim.otoroshi.extensions.waf.reputation

import com.cloud.apim.otoroshi.extensions.waf.access.Reader
import com.cloud.apim.otoroshi.extensions.waf.entities.*
import org.apache.pekko.actor.Cancellable
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.EntityLocationSupport
import otoroshi.next.extensions.*
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{Result, Results}
import play.api.{Configuration, Logger}

import java.util.concurrent.atomic.AtomicReference
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Random, Try}

class ReputationDatastores(env: Env, extensionId: AdminExtensionId) {
  val threatFeedDatastore: ThreatFeedDatastore           = new KvThreatFeedDatastore(extensionId, env.datastores.redis, env)
  val crowdSecBouncerDatastore: CrowdSecBouncerDatastore = new KvCrowdSecBouncerDatastore(extensionId, env.datastores.redis, env)
  val asnDatabaseDatastore: AsnDatabaseDatastore        = new KvAsnDatabaseDatastore(extensionId, env.datastores.redis, env)
  val geoDatabaseDatastore: GeoDatabaseDatastore        = new KvGeoDatabaseDatastore(extensionId, env.datastores.redis, env)
}

class ReputationState {

  private val _feeds    = new UnboundedTrieMap[String, ThreatFeed]()
  private val _bouncers = new UnboundedTrieMap[String, CrowdSecBouncer]()
  private val _asn      = new UnboundedTrieMap[String, AsnDatabase]()
  private val _geo      = new UnboundedTrieMap[String, GeoDatabase]()

  val registry: ReputationRegistry = new ReputationRegistry()

  def threatFeed(id: String): Option[ThreatFeed] = _feeds.get(id)
  def allThreatFeeds(): Seq[ThreatFeed]          = _feeds.values.toSeq
  def updateThreatFeeds(values: Seq[ThreatFeed]): Unit = {
    _feeds.addAll(values.map(v => (v.id, v))).remAll(_feeds.keySet.toSeq.diff(values.map(_.id)))
  }

  def asnDatabase(id: String): Option[AsnDatabase] = _asn.get(id)
  def allAsnDatabases(): Seq[AsnDatabase]         = _asn.values.toSeq
  def updateAsnDatabases(values: Seq[AsnDatabase]): Unit = {
    _asn.addAll(values.map(v => (v.id, v))).remAll(_asn.keySet.toSeq.diff(values.map(_.id)))
  }

  def geoDatabase(id: String): Option[GeoDatabase] = _geo.get(id)
  def allGeoDatabases(): Seq[GeoDatabase]         = _geo.values.toSeq
  def updateGeoDatabases(values: Seq[GeoDatabase]): Unit = {
    _geo.addAll(values.map(v => (v.id, v))).remAll(_geo.keySet.toSeq.diff(values.map(_.id)))
  }

  def crowdSecBouncer(id: String): Option[CrowdSecBouncer] = _bouncers.get(id)
  def allCrowdSecBouncers(): Seq[CrowdSecBouncer]          = _bouncers.values.toSeq
  def updateCrowdSecBouncers(values: Seq[CrowdSecBouncer]): Unit = {
    _bouncers.addAll(values.map(v => (v.id, v))).remAll(_bouncers.keySet.toSeq.diff(values.map(_.id)))
  }
}

/**
 * Everything the reputation layer needs, packaged so the WAF extension only has to delegate.
 *
 * It is deliberately a module inside the existing extension rather than a second extension: the
 * WAF entities, plugins, storage keys and API group are untouched, and an operator who upgrades
 * without configuring a single feed sees no behaviour change at all.
 */
class ReputationModule(env: Env, extensionId: AdminExtensionId, configuration: Configuration) {

  private given ExecutionContext = env.otoroshiExecutionContext
  private given Materializer     = env.otoroshiMaterializer

  private val logger = Logger("cloud-apim-waf-reputation")

  private val enabled: Boolean = configuration.getOptional[Boolean]("reputation.enabled").getOrElse(true)
  private val tickInterval: FiniteDuration =
    configuration.getOptional[Long]("reputation.tick-interval-seconds").getOrElse(5L).max(1L).seconds

  private val datastores = new ReputationDatastores(env, extensionId)

  private val http: ReputationHttpClient = new EnvHttpClient(env)

  val states: ReputationState  = new ReputationState()
  val refresher: FeedRefresher   = new FeedRefresher(http, states.registry, logger)
  val asnRefresher: AsnRefresher = new AsnRefresher(http, states.registry, logger)
  val crowdsec: CrowdSecClient = new CrowdSecClient(http, states.registry, logger)

  // geolocation databases are files, memory-mapped: they live in a directory of their own, created
  // on first use so that a read-only filesystem fails one refresh, visibly, rather than the startup
  private lazy val geoWorkDir: java.nio.file.Path =
    configuration.getOptional[String]("reputation.geo.work-dir").filter(_.trim.nonEmpty) match {
      case Some(dir) => java.nio.file.Files.createDirectories(java.nio.file.Paths.get(dir))
      case None      => java.nio.file.Files.createTempDirectory("cloud-apim-waf-geo-")
    }

  // a replaced generation is closed a minute later: a lookup that already holds it gets to finish
  private def retireGeo(snapshot: GeoSnapshot): Unit = {
    env.otoroshiScheduler.scheduleOnce(60L.seconds)(closeGeo(snapshot))
    ()
  }

  private def closeGeo(snapshot: GeoSnapshot): Unit = {
    snapshot.reader.foreach(reader => Try(reader.close()))
    snapshot.file.foreach(file => Try(java.nio.file.Files.deleteIfExists(file)))
  }

  val geoRefresher: GeoRefresher = new GeoRefresher(http, states.registry, () => geoWorkDir, retireGeo, logger)

  // REP-5: dns blocklists for @rbl, through an asynchronous resolver started with the module
  val rblSettings: RblSettings = RblSettings.from(configuration)
  private val rblLookup        = new AtomicReference[Option[NettyRblLookup]](None)
  val rbl: RblResolver = new RblResolver(
    name =>
      rblLookup.get() match {
        case Some(lookup) => lookup.resolve(name)
        case None         => Future.failed(new IllegalStateException("the dns blocklist resolver is not running"))
      },
    rblSettings,
    (delay, value) => org.apache.pekko.pattern.after(delay, env.otoroshiScheduler)(value()),
    logger
  )

  private val ticker   = new AtomicReference[Option[Cancellable]](None)
  private val relay    = new AtomicReference[Option[org.apache.pekko.actor.ActorRef]](None)
  private val inFlight = new TrieMap[String, Boolean]()

  private val basePath = "/extensions/cloud-apim/extensions/waf/reputation"

  // -----------------------------------------------------------------------------------------------
  // lifecycle
  // -----------------------------------------------------------------------------------------------

  def start(): Unit = {
    if (rblSettings.enabled) {
      Try(new NettyRblLookup(rblSettings)) match {
        case scala.util.Success(lookup) => rblLookup.set(Some(lookup))
        case scala.util.Failure(err)    => logger.error("the dns blocklist resolver could not start, @rbl will never match", err)
      }
    }
    if (enabled) {
      // nodes stagger their first tick so a cluster restart does not hit every feed provider at once
      val initialDelay = (5L + Random.nextInt(20)).seconds
      ticker.set(Some(env.otoroshiScheduler.scheduleWithFixedDelay(initialDelay, tickInterval)(() => tick())))
      startWafRelay()
      logger.info(s"the WAF reputation module is enabled (tick every ${tickInterval.toSeconds}s)")
    }
  }

  def stop(): Unit = {
    ticker.getAndSet(None).foreach(_.cancel())
    states.registry.allGeoSnapshots.keys.flatMap(states.registry.removeGeoSnapshot).foreach(closeGeo)
    rblLookup.getAndSet(None).foreach(_.close())
    relay.getAndSet(None).foreach { actor =>
      env.analyticsActorSystem.eventStream.unsubscribe(actor)
      env.analyticsActorSystem.stop(actor)
    }
  }

  /**
   * Subscribes to the analytics event stream so waf detections can be reported to CrowdSec
   * without the waf plugin being aware of it.
   *
   * Otoroshi only publishes plugin events on that stream when `useEventStreamForScriptEvents`
   * is on — it is by default. When it is off the relay would be silently inert, so say so at
   * startup rather than let an operator believe detections are being reported.
   */
  private def startWafRelay(): Unit = {
    given Env = env
    if (!env.useEventStreamForScriptEvents) {
      logger.warn(
        "'otoroshi.options.useEventStreamForScriptEvents' is off, so waf detections cannot be relayed to CrowdSec"
      )
    } else {
      val actor = env.analyticsActorSystem.actorOf(WafDetectionRelay.props(this, logger))
      env.analyticsActorSystem.eventStream.subscribe(actor, classOf[otoroshi.events.AnalyticEvent])
      relay.set(Some(actor))
    }
  }

  def syncStates(): Future[Unit] = {
    given Env = env
    for {
      feeds    <- datastores.threatFeedDatastore.findAllAndFillSecrets()
      bouncers <- datastores.crowdSecBouncerDatastore.findAllAndFillSecrets()
      asnDbs   <- datastores.asnDatabaseDatastore.findAllAndFillSecrets()
      geoDbs   <- datastores.geoDatabaseDatastore.findAllAndFillSecrets()
    } yield {
      states.updateThreatFeeds(feeds)
      states.updateCrowdSecBouncers(bouncers)
      states.updateAsnDatabases(asnDbs)
      states.registry.retainAsnSnapshots(asnDbs.map(_.id).toSet)
      states.updateGeoDatabases(geoDbs)
      // a deleted database releases its file, after the same grace as a replaced one
      states.registry.allGeoSnapshots.keySet.diff(geoDbs.map(_.id).toSet).flatMap(states.registry.removeGeoSnapshot).foreach(retireGeo)
      // drop the runtime index of anything that no longer exists
      states.registry.retainSnapshots(feeds.map(_.id).toSet)
      val bouncerIds = bouncers.map(_.id).toSet
      states.registry.allCrowdSecStores.keySet.diff(bouncerIds).foreach(crowdsec.forget)
      states.registry.retainCrowdSecStores(bouncerIds)
      ()
    }
  }

  def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = Seq(
    AdminExtensionEntity(ThreatFeed.resource(env, datastores, states)),
    AdminExtensionEntity(CrowdSecBouncer.resource(env, datastores, states)),
    AdminExtensionEntity(AsnDatabase.resource(env, datastores, states)),
    AdminExtensionEntity(GeoDatabase.resource(env, datastores, states))
  )

  // -----------------------------------------------------------------------------------------------
  // scheduled work
  // -----------------------------------------------------------------------------------------------

  private def tick(): Unit = {
    Try {
      val now = System.currentTimeMillis()
      states.allThreatFeeds().filter(_.usable).foreach { feed =>
        guard(s"feed:${feed.id}", refresher.isDue(feed, now))(refresher.refresh(feed).map(_ => ()))
      }
      states.allAsnDatabases().filter(_.usable).foreach { db =>
        guard(s"asn:${db.id}", asnRefresher.isDue(db, now))(asnRefresher.refresh(db).map(_ => ()))
      }
      states.allGeoDatabases().filter(_.usable).foreach { db =>
        guard(s"geo:${db.id}", geoRefresher.isDue(db, now))(geoRefresher.refresh(db).map(_ => ()))
      }
      states.allCrowdSecBouncers().foreach { bouncer =>
        guard(s"pull:${bouncer.id}", bouncer.pullUsable && crowdsec.isPullDue(bouncer, now))(
          crowdsec.pull(bouncer).map(_ => ())
        )
        guard(s"push:${bouncer.id}", bouncer.pushUsable && crowdsec.isPushDue(bouncer, now))(
          crowdsec.flush(bouncer).map(_ => ())
        )
      }
    } match {
      case scala.util.Failure(err) => logger.error("reputation tick failed", err)
      case _                       => ()
    }
  }

  /** Never lets two refreshes of the same source overlap, however slow the source is. */
  private def guard(key: String, due: Boolean)(work: => Future[Unit]): Unit = {
    if (due && inFlight.putIfAbsent(key, true).isEmpty) {
      work.andThen { case _ => inFlight.remove(key) }
      ()
    }
  }

  // -----------------------------------------------------------------------------------------------
  // lookup, used by the plugins
  // -----------------------------------------------------------------------------------------------

  def lookup(ip: String, feedIds: Seq[String], bouncerIds: Seq[String]): ReputationVerdict = {
    val feeds = if (feedIds.isEmpty) states.allThreatFeeds().filter(_.enabled)
                else feedIds.flatMap(states.threatFeed).filter(_.enabled)
    val bouncers = if (bouncerIds.isEmpty) states.allCrowdSecBouncers().filter(_.enabled)
                   else bouncerIds.flatMap(states.crowdSecBouncer).filter(_.enabled)
    states.registry.lookup(ip, feeds, bouncers, states.allAsnDatabases().filter(_.enabled))
  }

  /**
   * The network an address belongs to, from the first enabled asn database that knows it.
   *
   * This is display, not scoring: the consoles show where a caller comes from next to its address.
   * The country is the one the network is registered in, which is close enough to tell a french
   * isp from a us cloud, but is not a geolocation of the address itself.
   */
  def network(ip: String): Option[AsnRecord] =
    states.allAsnDatabases().iterator.filter(_.enabled).flatMap(db => states.registry.asnSnapshot(db.id)).flatMap(_.ranges.get(ip)).nextOption()

  /** The enabled geolocation databases that have something loaded, in a stable order. */
  private def loadedGeoDatabases(): Seq[(GeoDatabase, GeoSnapshot)] =
    states.allGeoDatabases().filter(_.enabled).sortBy(_.id).flatMap(db => states.registry.geoSnapshot(db.id).filter(_.loaded).map(db -> _))

  /** Where an address is, from the first loaded geolocation database that knows it. */
  def geolocate(ip: String): Option[GeoLocation] =
    loadedGeoDatabases().iterator.flatMap { case (_, snapshot) => snapshot.lookup(ip) }.nextOption()

  /**
   * Called for every waf trail event.
   *
   * Only bouncers that opted in receive anything, and by default only enforced blocks are
   * reported — a WAF running in monitoring mode should not be quietly getting addresses banned
   * elsewhere. A request nothing was detected on is never reported.
   */
  def onWafDetection(event: JsValue): Unit = {
    val targets = states.allCrowdSecBouncers().filter(_.relaysWafDetections)
    if (targets.nonEmpty && WafDetectionRelay.detected(event)) {
      val hasBlock = (event \ "block").asOpt[JsObject].isDefined
      val enforced = hasBlock && event.select("blocking").asOpt[Boolean].getOrElse(false)
      val eligible = targets.filter(b => enforced || b.pushWafMonitored)
      if (eligible.nonEmpty) {
        WafDetectionRelay.clientIp(event).foreach { ip =>
          val message = WafDetectionRelay.message(event, enforced)
          eligible.foreach(bouncer => crowdsec.enqueue(bouncer, CrowdSecSignal(ip, message)))
        }
      }
    }
  }

  def reportToCrowdSec(ip: String, message: String, bouncerIds: Seq[String]): Unit = {
    val bouncers = if (bouncerIds.isEmpty) states.allCrowdSecBouncers()
                   else bouncerIds.flatMap(states.crowdSecBouncer)
    bouncers.filter(_.pushUsable).foreach(b => crowdsec.enqueue(b, CrowdSecSignal(ip, message)))
  }

  // -----------------------------------------------------------------------------------------------
  // backoffice routes
  // -----------------------------------------------------------------------------------------------

  def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_catalog",
      wantsBody = false,
      handle = (_, _, _, _) => Results.Ok(ThreatFeedCatalog.json).vfuture
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_status",
      wantsBody = false,
      handle = (_, _, user, _) => status(Reader.of(user)(using env)).map(s => Results.Ok(s))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_template",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleTemplate)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_refresh",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleRefresh)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_rollback",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleRollback)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_lookup",
      wantsBody = true,
      handle = (_, _, user, body) => withJsonBody(body)(handleLookup(Reader.of(user)(using env), _))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_geo",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleGeo)
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_crowdsec_sync",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(handleCrowdSecSync)
    )
  )

  /**
   * The state of every source. The urls are read from the store, where they hold a reference to a vault
   * and not the secret it stands for.
   */
  private def status(reader: Reader): Future[JsValue] = {
    given Env = env
    for {
      feeds    <- datastores.threatFeedDatastore.findAll()
      asn      <- datastores.asnDatabaseDatastore.findAll()
      geo      <- datastores.geoDatabaseDatastore.findAll()
      bouncers <- datastores.crowdSecBouncerDatastore.findAll()
    } yield statusWith((feeds.map(f => f.id -> f.url) ++ asn.map(d => d.id -> d.url) ++ geo.map(d => d.id -> d.url) ++ bouncers.map(b => b.id -> b.lapiUrl)).toMap, reader)
  }

  private def statusWith(stored: Map[String, String], reader: Reader): JsValue = {
    val feeds = states.allThreatFeeds().filter(reader.reads).map { feed =>
      val snapshot = states.registry.snapshot(feed.id)
      Json.obj(
        "id"       -> feed.id,
        "name"     -> feed.name,
        "enabled"  -> feed.enabled,
        "url"      -> SourceUrl.shown(stored.get(feed.id), feed.url),
        "format"   -> feed.format,
        "action"   -> feed.action,
        "weight"   -> feed.weight,
        "tag"      -> feed.effectiveTag,
        "snapshot" -> snapshot.map(_.json).getOrElse(JsNull).asValue,
        "previous" -> states.registry.previousSnapshot(feed.id).map(_.json).getOrElse(JsNull).asValue
      )
    }
    val asn = states.allAsnDatabases().filter(reader.reads).map { db =>
      Json.obj(
        "id"       -> db.id,
        "name"     -> db.name,
        "enabled"  -> db.enabled,
        "url"      -> SourceUrl.shown(stored.get(db.id), db.url),
        "snapshot" -> states.registry.asnSnapshot(db.id).map(_.json).getOrElse(JsNull).asValue
      )
    }
    val geo = states.allGeoDatabases().filter(reader.reads).map { db =>
      Json.obj(
        "id"       -> db.id,
        "name"     -> db.name,
        "enabled"  -> db.enabled,
        "url"      -> SourceUrl.shown(stored.get(db.id), db.url),
        "snapshot" -> states.registry.geoSnapshot(db.id).map(s => geoJson(s, stored.get(db.id))).getOrElse(JsNull).asValue
      )
    }
    val bouncers = states.allCrowdSecBouncers().filter(reader.reads).map { bouncer =>
      Json.obj(
        "id"            -> bouncer.id,
        "name"          -> bouncer.name,
        "enabled"       -> bouncer.enabled,
        "lapi_url"      -> SourceUrl.shown(stored.get(bouncer.id), bouncer.lapiUrl),
        "action"        -> bouncer.action,
        "weight"        -> bouncer.weight,
        "push_enabled"  -> bouncer.pushEnabled,
        "pending_push"  -> crowdsec.pendingPushes(bouncer.id),
        "store"         -> states.registry.crowdSecStoreOpt(bouncer.id).map(_.status).getOrElse(JsNull).asValue
      )
    }
    Json.obj("feeds" -> JsArray(feeds), "crowdsec" -> JsArray(bouncers), "asn" -> JsArray(asn), "geo" -> JsArray(geo), "rbl" -> rbl.status)
  }

  /** A geolocation snapshot says which file it holds: only where from, when the vault has a part of its path. */
  private def geoJson(snapshot: GeoSnapshot, stored: Option[String]): JsValue =
    if (stored.exists(!SourceUrl.hasReference(_))) snapshot.json
    else snapshot.json.as[JsObject] ++ Json.obj("url" -> snapshot.url.map(SourceUrl.origin))

  private def handleTemplate(body: JsValue): Future[Result] = {
    body.select("entry").asOptString.flatMap(id => ThreatFeed.fromCatalog(id, env)) match {
      case None       => Results.Ok(Json.obj("done" -> false, "error" -> "unknown catalog entry")).vfuture
      case Some(feed) => Results.Ok(Json.obj("done" -> true, "feed" -> feed.json)).vfuture
    }
  }

  private def handleRefreshAsn(): Future[Result] = {
    val dbs = states.allAsnDatabases().filter(_.usable)
    if (dbs.isEmpty) Results.Ok(Json.obj("done" -> false, "error" -> "no usable asn database")).vfuture
    else Future.sequence(dbs.map(asnRefresher.refresh)).map { snaps =>
      Results.Ok(Json.obj("done" -> true, "snapshots" -> JsArray(snaps.map(_.json))))
    }
  }

  private def handleRefreshGeo(): Future[Result] = {
    val dbs = states.allGeoDatabases().filter(_.usable)
    if (dbs.isEmpty) Results.Ok(Json.obj("done" -> false, "error" -> "no usable geolocation database")).vfuture
    else {
      given Env = env
      for {
        stored <- datastores.geoDatabaseDatastore.findAll().map(_.map(d => d.id -> d.url).toMap)
        snaps  <- Future.sequence(dbs.map(db => geoRefresher.refresh(db).map(db -> _)))
      } yield Results.Ok(Json.obj("done" -> snaps.forall(_._2.error.isEmpty), "snapshots" -> JsArray(snaps.map { case (db, s) => geoJson(s, stored.get(db.id)) })))
    }
  }

  private def handleRefresh(body: JsValue): Future[Result] = {
    if (body.select("asn").asOpt[Boolean].contains(true)) return handleRefreshAsn()
    if (body.select("geo").asOpt[Boolean].contains(true)) return handleRefreshGeo()
    val requested = body.select("feed").asOptString
    // naming a feed is asking for what it serves now, even what it was rolled back from. Refreshing them all is not
    requested.foreach(states.registry.liftRollback)
    val feeds     = requested match {
      case Some(id) => states.threatFeed(id).toSeq
      case None     => states.allThreatFeeds().filter(_.usable)
    }
    if (feeds.isEmpty) {
      Results.Ok(Json.obj("done" -> false, "error" -> "no matching feed")).vfuture
    } else {
      Future.sequence(feeds.map(refresher.refresh)).map { snapshots =>
        Results.Ok(Json.obj("done" -> true, "snapshots" -> JsArray(snapshots.map(_.json))))
      }
    }
  }

  private def handleRollback(body: JsValue): Future[Result] = {
    body.select("feed").asOptString match {
      case None     => Results.Ok(Json.obj("done" -> false, "error" -> "no feed provided")).vfuture
      case Some(id) =>
        states.registry.rollbackSnapshot(id) match {
          case None           =>
            Results.Ok(Json.obj("done" -> false, "error" -> "no previous snapshot to roll back to")).vfuture
          case Some(restored) =>
            logger.warn(s"threat feed '$id' rolled back to its previous snapshot (${restored.entries} entries)")
            Results.Ok(Json.obj("done" -> true, "snapshot" -> restored.json)).vfuture
        }
    }
  }

  /** What the lists the reader may read say of an address. */
  private def handleLookup(reader: Reader, body: JsValue): Future[Result] = {
    body.select("ip").asOptString.map(_.trim).filter(_.nonEmpty) match {
      case None     => Results.Ok(Json.obj("done" -> false, "error" -> "no ip provided")).vfuture
      case Some(ip) =>
        val feedIds    = body.select("feeds").asOpt[Seq[String]].getOrElse(Seq.empty)
        val bouncerIds = body.select("crowdsec").asOpt[Seq[String]].getOrElse(Seq.empty)
        val verdict    =
          if (reader.all) lookup(ip, feedIds, bouncerIds)
          else
            states.registry.lookup(
              ip,
              states.allThreatFeeds().filter(f => f.enabled && (feedIds.isEmpty || feedIds.contains(f.id)) && reader.reads(f)),
              states.allCrowdSecBouncers().filter(b => b.enabled && (bouncerIds.isEmpty || bouncerIds.contains(b.id)) && reader.reads(b)),
              states.allAsnDatabases().filter(db => db.enabled && reader.reads(db))
            )
        Results.Ok(Json.obj("done" -> true, "verdict" -> verdict.json)).vfuture
    }
  }

  /**
   * Batched, because a table of callers asks for a page worth of addresses at once.
   *
   * The network comes from the asn databases and the location from the geolocation ones. When both
   * answer, `country` is where the address is rather than where its network is registered.
   */
  private def handleGeo(body: JsValue): Future[Result] = {
    val ips       = body.select("ips").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty).distinct.take(500)
    val geoLoaded = loadedGeoDatabases()
    val results   = ips.map { ip =>
      val net = network(ip)
      val loc = geolocate(ip)
      val merged = (net, loc) match {
        case (None, None)        => JsNull
        case (n, l)              =>
          n.map(_.json.as[JsObject]).getOrElse(Json.obj()) ++ l.map(_.json.as[JsObject]).getOrElse(Json.obj()) ++ Json.obj(
            "country" -> l.flatMap(_.countryCode).orElse(n.map(_.country)),
            "located" -> l.isDefined
          )
      }
      ip -> merged
    }
    val sources = states.allAsnDatabases().count(db => db.enabled && states.registry.asnSnapshot(db.id).exists(_.entries > 0)) + geoLoaded.size
    // the free databases are licensed on the condition that whoever displays them says where from
    val attributions = geoLoaded.collect {
      case (db, _) if db.attribution.trim.nonEmpty => Json.obj("text" -> db.attribution.trim, "url" -> db.attributionUrl.trim)
    }.distinct
    Results.Ok(Json.obj("done" -> true, "sources" -> sources, "attributions" -> JsArray(attributions), "results" -> JsObject(results))).vfuture
  }

  private def handleCrowdSecSync(body: JsValue): Future[Result] = {
    val bouncers = body.select("bouncer").asOptString match {
      case Some(id) => states.crowdSecBouncer(id).toSeq
      case None     => states.allCrowdSecBouncers().filter(_.pullUsable)
    }
    if (bouncers.isEmpty) {
      Results.Ok(Json.obj("done" -> false, "error" -> "no matching crowdsec bouncer")).vfuture
    } else {
      Future.sequence(bouncers.map(b => crowdsec.pull(b).map(res => (b, res)))).map { results =>
        Results.Ok(
          Json.obj(
            "done"    -> true,
            "results" -> JsArray(results.map { case (bouncer, res) =>
              Json.obj(
                "id"        -> bouncer.id,
                "name"      -> bouncer.name,
                "ok"        -> res.isRight,
                "decisions" -> res.toOption.getOrElse(0),
                "error"     -> res.left.toOption
              )
            })
          )
        )
      }
    }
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
      logger.error("reputation backoffice call failed", err)
      Results.Ok(Json.obj("done" -> false, "error" -> err.getMessage))
    }
  }
}
