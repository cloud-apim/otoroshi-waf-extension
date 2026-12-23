package com.cloud.apim.otoroshi.extensions.waf.patterns

import com.cloud.apim.otoroshi.extensions.waf.entities.ThreatAdvisor
import com.cloud.apim.otoroshi.extensions.waf.security.SharedStateStore
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, LongAdder}
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** What the plugin of a route asks of the detection, published along with what it counted. */
final case class PatternSettings(
    mode: String = "review",
    detector: DetectorSettings = DetectorSettings(),
    ruleTtlSeconds: Long = 3600L,
    ruleWeight: Int = 80,
    advisor: Option[String] = None
) {
  def json: JsObject = Json.obj(
    "mode"             -> mode,
    "min_requests"     -> detector.minRequests,
    "min_sources"      -> detector.minSources,
    "surge_factor"     -> detector.surgeFactor,
    "min_score"        -> detector.minScore,
    "min_coverage"     -> detector.minCoverage,
    "max_collateral"   -> detector.maxCollateral,
    "learning_windows" -> detector.learningWindows,
    "rule_ttl_seconds" -> ruleTtlSeconds,
    "rule_weight"      -> ruleWeight,
    "advisor"          -> advisor
  )
}

object PatternSettings {
  val modes: Seq[String] = Seq("observe", "review", "autonomous")

  def read(json: JsObject): PatternSettings = {
    val d = DetectorSettings()
    PatternSettings(
      mode = (json \ "mode").asOpt[String].filter(modes.contains).getOrElse("review"),
      detector = DetectorSettings(
        minRequests = (json \ "min_requests").asOpt[Long].getOrElse(d.minRequests),
        minSources = (json \ "min_sources").asOpt[Long].getOrElse(d.minSources),
        surgeFactor = (json \ "surge_factor").asOpt[Double].getOrElse(d.surgeFactor),
        minScore = (json \ "min_score").asOpt[Int].getOrElse(d.minScore),
        minCoverage = (json \ "min_coverage").asOpt[Double].getOrElse(d.minCoverage),
        maxCollateral = (json \ "max_collateral").asOpt[Double].getOrElse(d.maxCollateral),
        learningWindows = (json \ "learning_windows").asOpt[Int].getOrElse(d.learningWindows)
      ),
      ruleTtlSeconds = (json \ "rule_ttl_seconds").asOpt[Long].getOrElse(3600L),
      ruleWeight = (json \ "rule_weight").asOpt[Int].getOrElse(80),
      advisor = (json \ "advisor").asOpt[String].filter(_.nonEmpty)
    )
  }
}

/** An attack pattern detected on a route, with everything it was judged on. */
final case class PatternDetection(
    id: String,
    routeId: String,
    routeName: String,
    pattern: Pattern,
    networkName: Option[String],
    firstSeen: Long,
    lastSeen: Long,
    score: Int,
    reasons: Seq[PatternReason],
    stats: PatternStats,
    samples: Seq[String],
    rule: Option[RuleProposal],
    noRule: Option[String],
    settings: PatternSettings,
    advice: Option[PatternAdvice] = None
) {
  def hostile: Boolean = reasons.exists(_.hostile)

  def label: String = pattern.values.map {
    case (PatternAttribute.Network, v) => s"network ${networkName.fold(v)(n => s"$v $n")}"
    case (a, v)                        => s"${a.label} $v"
  }.mkString(", ")

  def json: JsObject = Json.obj(
    "id"           -> id,
    "route_id"     -> routeId,
    "route_name"   -> routeName,
    "pattern"      -> pattern.json,
    "label"        -> label,
    "network_name" -> networkName,
    "first_seen"   -> firstSeen,
    "last_seen"    -> lastSeen,
    "score"        -> score,
    "hostile"      -> hostile,
    "reasons"      -> JsArray(reasons.map(_.json)),
    "stats"        -> stats.json,
    "samples"      -> samples,
    "rule"         -> rule.map(_.json),
    "no_rule"      -> noRule,
    "settings"     -> settings.json,
    "advice"       -> advice.map(_.json)
  )
}

object PatternDetection {
  def read(json: JsValue): Option[PatternDetection] = Try {
    PatternDetection(
      id = (json \ "id").as[String],
      routeId = (json \ "route_id").as[String],
      routeName = (json \ "route_name").asOpt[String].getOrElse(""),
      pattern = Pattern.read((json \ "pattern").as[JsObject]),
      networkName = (json \ "network_name").asOpt[String],
      firstSeen = (json \ "first_seen").asOpt[Long].getOrElse(0L),
      lastSeen = (json \ "last_seen").asOpt[Long].getOrElse(0L),
      score = (json \ "score").asOpt[Int].getOrElse(0),
      reasons = (json \ "reasons").asOpt[Seq[JsValue]].getOrElse(Seq.empty).map(PatternReason.read),
      stats = PatternStats.read((json \ "stats").asOpt[JsObject].getOrElse(Json.obj())),
      samples = (json \ "samples").asOpt[Seq[String]].getOrElse(Seq.empty),
      rule = (json \ "rule").asOpt[JsObject].map(RuleProposal.read),
      noRule = (json \ "no_rule").asOpt[String],
      settings = PatternSettings.read((json \ "settings").asOpt[JsObject].getOrElse(Json.obj())),
      advice = (json \ "advice").asOpt[JsObject].map(PatternAdvice.read)
    )
  }.toOption
}

/**
 * Where a detection stands, and who said so.
 *
 *  - `observed`: reported, with no rule to decide on
 *  - `proposed`: a rule waits for someone
 *  - `active`: its rule is in force until `until`, and is `expired` after it
 *  - `stopped`: someone ended the rule early
 *  - `dismissed`: someone said it is not an attack, so it is learned as usual traffic
 */
final case class PatternDecision(state: String, at: Long, by: String, until: Option[Long] = None, note: Option[String] = None) {
  def stateAt(now: Long): String = if (state == PatternDecision.Active && until.exists(_ <= now)) PatternDecision.Expired else state
  def json: JsObject             = Json.obj("state" -> state, "at" -> at, "by" -> by, "until" -> until, "note" -> note)
}

object PatternDecision {
  val Observed: String  = "observed"
  val Proposed: String  = "proposed"
  val Active: String    = "active"
  val Expired: String   = "expired"
  val Stopped: String   = "stopped"
  val Dismissed: String = "dismissed"

  /** Who decides when nobody does. */
  val Fabric: String = "the pattern guard"

  def read(json: JsValue): Option[PatternDecision] = (json \ "state").asOpt[String].map { s =>
    PatternDecision(
      s,
      (json \ "at").asOpt[Long].getOrElse(0L),
      (json \ "by").asOpt[String].getOrElse(""),
      (json \ "until").asOpt[Long],
      (json \ "note").asOpt[String]
    )
  }
}

final case class PatternView(detection: PatternDetection, decision: PatternDecision) {
  def id: String = detection.id
  def state(now: Long): String = decision.stateAt(now)
  def json(now: Long, hits: Long = 0L): JsObject = detection.json ++ Json.obj(
    "state"      -> state(now),
    "until"      -> decision.until,
    "decided_at" -> decision.at,
    "decided_by" -> decision.by,
    "note"       -> decision.note,
    "hits"       -> hits
  )
}

/** The pace of the detection, for the whole gateway. */
final case class EngineSettings(
    windowMillis: Long = 600000L,
    publishMillis: Long = 30000L,
    analyseMillis: Long = 60000L,
    settleMillis: Long = 60000L,
    goneMillis: Long = 3600000L,
    historyDays: Int = 8,
    maxHistoryKeys: Int = 500,
    retentionMillis: Long = 7L * 24L * 3600L * 1000L,
    maxDetections: Int = 500,
    maxActivePerRoute: Int = 5,
    limits: CollectorLimits = CollectorLimits()
)

/**
 * From counts to rules, off the request (BEH-7, BEH-8).
 *
 * Each node counts and publishes its windows. Once a minute one node, the first to claim the minute in
 * the shared state, merges what every node published, compares it with the past of each route, and
 * writes what it finds; once a window is over, one node adds it to the past. Every node reads the
 * detections back on the tick, so a rule put in force anywhere is applied everywhere within seconds,
 * from memory.
 *
 * What the analysis writes and what people decide are kept in two places, so a decision taken while an
 * analysis runs is never lost to it.
 */
final class PatternEngine(
    prefix: String,
    nodeId: String,
    store: SharedStateStore,
    val settings: EngineSettings,
    advisors: String => Option[ThreatAdvisor],
    advising: PatternAdvising,
    onDetected: PatternView => Unit,
    logger: Logger,
    clock: () => Long = () => System.currentTimeMillis()
)(using ec: ExecutionContext) {

  import PatternDecision.*

  val collector: PatternCollector = new PatternCollector(settings.windowMillis, settings.limits)

  private val detectionsKey = s"$prefix:detections"
  private val decisionsKey  = s"$prefix:decisions"
  private def windowKey(w: Long): String       = s"$prefix:windows:$w"
  private def historyKey(route: String): String = s"$prefix:history:$route"
  private def hitsKey(id: String): String      = s"$prefix:hits:$id"
  private val day = 24L * 3600L * 1000L

  private val views                                          = new TrieMap[String, PatternView]()
  @volatile private var rules: Map[String, Seq[PatternView]] = Map.empty
  private val hits                                           = new TrieMap[String, LongAdder]()
  private val histories                                      = new TrieMap[String, (Long, RouteHistory)]()

  private val lastPublish = new AtomicLong(0L)
  private val lastSlot    = new AtomicLong(0L)
  private val running     = new AtomicBoolean(false)

  @volatile var lastAnalysis: Long        = 0L
  @volatile var lastError: Option[String] = None

  // ---------------------------------------------------------------------------------------------
  // the request: memory only
  // ---------------------------------------------------------------------------------------------

  /** The rule in force that matches a request of this route, if any. */
  def matching(routeId: String, key: PatternKey, now: Long): Option[PatternView] =
    rules.get(routeId).flatMap(_.find(v => v.state(now) == Active && v.detection.rule.exists(_.pattern.matches(key) == PatternMatch.Yes))).map { v =>
      hits.getOrElseUpdate(v.id, new LongAdder()).increment()
      v
    }

  // ---------------------------------------------------------------------------------------------
  // the tick
  // ---------------------------------------------------------------------------------------------

  def tick(): Future[Unit] =
    if (!running.compareAndSet(false, true)) Future.unit
    else {
      val now  = clock()
      val slot = now / settings.analyseMillis
      (for {
        _     <- refresh()
        _     <- if (now - lastPublish.get() >= settings.publishMillis) { lastPublish.set(now); publish(now) } else Future.unit
        first <- if (lastSlot.getAndSet(slot) < slot) claim(s"analyse:$slot", settings.analyseMillis * 2) else Future.successful(false)
        _     <- if (first) analyse(now).flatMap(_ => fold(now)) else Future.unit
      } yield lastError = None)
        .recover { case e =>
          lastError = Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
          logger.error("the attack pattern detection could not run", e)
        }
        .andThen { case _ => running.set(false) }
    }

  /** True for the first node to ask, on every node of the cluster. */
  private def claim(what: String, ttl: Long): Future[Boolean] = {
    val key = s"$prefix:lock:$what"
    store.incrBy(key, 1L).flatMap { n =>
      if (n == 1L) store.pexpire(key, ttl).map(_ => true) else Future.successful(false)
    }
  }

  private def inOrder[A](values: Seq[A])(f: A => Future[Unit]): Future[Unit] =
    values.foldLeft(Future.unit)((acc, a) => acc.flatMap(_ => f(a)))

  def publish(now: Long): Future[Unit] = {
    val counted = hits.toSeq.map { case (id, n) => (id, n.sumThenReset()) }.filter(_._2 > 0L)
    for {
      _ <- inOrder(collector.drain(now)) { w =>
             for {
               _ <- store.hset(windowKey(w.window), s"$nodeId|${w.routeId}", Json.stringify(w.json))
               _ <- store.pexpire(windowKey(w.window), settings.windowMillis * 3 + settings.settleMillis)
             } yield ()
           }
      _ <- inOrder(counted) { case (id, n) => store.incrBy(hitsKey(id), n).flatMap(_ => store.pexpire(hitsKey(id), settings.retentionMillis * 2)) }
    } yield ()
  }

  /** What every node counted in a window, by route. */
  def windowOf(w: Long): Future[Seq[RouteWindow]] =
    store.hgetall(windowKey(w)).map { raw =>
      raw.values.toSeq
        .flatMap(v => Try(Json.parse(v)).toOption.flatMap(RouteWindow.read))
        .groupBy(_.routeId)
        .values
        .map(_.reduce(_.merge(_)))
        .toSeq
    }

  def historyOf(routeId: String, now: Long): Future[RouteHistory] =
    histories.get(routeId).filter(_._1 > now - settings.windowMillis / 2) match {
      case Some((_, history)) => Future.successful(history)
      case None               =>
        store.hgetall(historyKey(routeId)).map { days =>
          val history = days.values.flatMap(v => Try(Json.parse(v)).toOption).map(RouteHistory.read).foldLeft(RouteHistory.empty)(_.merge(_))
          histories.put(routeId, (now, history))
          if (histories.size > 5000) histories.filterInPlace { case (_, (at, _)) => at > now - settings.windowMillis }
          history
        }
    }

  /** Looks for attacks in the current window, and in the last one until it is added to the past. */
  def analyse(now: Long): Future[Unit] = {
    val current = collector.windowOf(now)
    val recent  = if (now < current * settings.windowMillis + settings.settleMillis) Seq(current - 1, current) else Seq(current)
    inOrder(recent) { w =>
      windowOf(w).flatMap(inOrder(_) { route =>
        historyOf(route.routeId, now).flatMap { history =>
          val asked = PatternSettings.read(route.settings)
          inOrder(PatternDetector.analyse(route, history, asked.detector))(f => reconcile(route, f, asked, now))
        }
      })
    }.map(_ => lastAnalysis = now)
  }

  /** Adds the windows that are over to the past of their routes, once each. */
  def fold(now: Long): Future[Unit] = {
    val current = collector.windowOf(now)
    inOrder(Seq(current - 2, current - 1).filter(w => (w + 1) * settings.windowMillis + settings.settleMillis <= now)) { w =>
      claim(s"fold:$w", settings.windowMillis * 6).flatMap {
        case false => Future.unit
        case true  =>
          val today = (w * settings.windowMillis) / day
          windowOf(w).flatMap(inOrder(_) { route =>
            val except = of(route.routeId).filterNot(_.decision.state == Dismissed).map(_.detection.pattern)
            for {
              days <- store.hgetall(historyKey(route.routeId))
              past  = days.get(today.toString).flatMap(v => Try(Json.parse(v)).toOption).map(RouteHistory.read).getOrElse(RouteHistory.empty)
              _    <- store.hset(historyKey(route.routeId), today.toString, Json.stringify(past.learn(route, except, settings.maxHistoryKeys).json))
              _    <- store.hdel(historyKey(route.routeId), days.keys.toSeq.filter(_.toLongOption.forall(_ <= today - settings.historyDays)))
              _    <- store.pexpire(historyKey(route.routeId), (settings.historyDays + 1) * day)
            } yield {
              histories.remove(route.routeId)
              ()
            }
          })
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // detections
  // ---------------------------------------------------------------------------------------------

  private def of(routeId: String): Seq[PatternView] = views.values.filter(_.detection.routeId == routeId).toSeq

  private def reconcile(route: RouteWindow, f: PatternFinding, asked: PatternSettings, now: Long): Future[Unit] = {
    // one that is dismissed or in force answers for all the others that describe the same attack
    val known = of(route.routeId)
      .filter(v => v.detection.pattern.related(f.pattern) || v.detection.rule.exists(_.pattern.related(f.pattern)))
      .sortBy(v => (Seq(Dismissed, Active, Proposed, Stopped).indexOf(v.state(now)) match { case -1 => 9; case i => i }, -v.detection.lastSeen))
      .headOption
    known match {
      case Some(view) =>
        val state   = view.state(now)
        // it had gone, and this is a new wave of it: whoever handled the last one has to hear of this one
        val back    = state != Active && state != Dismissed && now - view.detection.lastSeen >= settings.goneMillis
        // a rule someone was shown, or that is in force, does not change under them
        val settled = view.detection.rule.isDefined && state != Observed && state != Expired
        val updated = view.detection.copy(
          lastSeen = now,
          routeName = route.routeName,
          score = math.max(view.detection.score, f.score),
          reasons = f.reasons,
          stats = f.stats,
          samples = (view.detection.samples ++ f.samples).distinct.take(PatternCounts.MaxSamples),
          rule = if (settled) view.detection.rule else f.rule.toOption,
          noRule = if (settled) None else f.rule.left.toOption,
          settings = asked
        )
        val again   = (state == Observed && updated.rule.isDefined && asked.mode != "observe") || (state == Expired && now > view.decision.until.getOrElse(0L)) || back
        save(updated).flatMap { _ =>
          if (!again) Future.unit
          else {
            val fresh    = initial(updated, now)
            // someone ended this rule: it does not go back in force without someone
            val decision =
              if (state == Stopped && fresh.state == Active) PatternDecision(Proposed, now, Fabric, note = Some("someone stopped this rule, and the attack came back"))
              else fresh
            if (decision.state == Observed && state == Observed && !back) Future.unit
            else decided(updated.id, decision).map(_ => announce(PatternView(updated, decision)))
          }
        }
      case None       =>
        val fresh   = PatternDetection(
          id = PatternEngine.idOf(route.routeId, f.pattern),
          routeId = route.routeId,
          routeName = route.routeName,
          pattern = f.pattern,
          networkName = f.pattern.values.collectFirst { case (PatternAttribute.Network, v) => v }.flatMap(route.networks.get),
          firstSeen = now,
          lastSeen = now,
          score = f.score,
          reasons = f.reasons,
          stats = f.stats,
          samples = f.samples,
          rule = f.rule.toOption,
          noRule = f.rule.left.toOption,
          settings = asked
        )
        for {
          advice   <- advised(fresh)
          detection = fresh.copy(advice = advice)
          decision  = initial(detection, now)
          _        <- save(detection)
          _        <- decided(detection.id, decision)
        } yield {
          logger.info(s"attack pattern on ${detection.routeName}, score ${detection.score}, ${decision.state}: ${detection.label}")
          announce(PatternView(detection, decision))
        }
    }
  }

  private def announce(view: PatternView): Unit =
    Try(onDetected(view)).failed.foreach(e => logger.error("a listener of the attack patterns failed", e))

  private def advised(d: PatternDetection): Future[Option[PatternAdvice]] =
    d.settings.advisor.flatMap(advisors).filter(_.enabled) match {
      case None          => Future.successful(None)
      case Some(advisor) => advising.ask(advisor, d).map(Some(_)).recover { case _ => None }
    }

  /** What happens to a detection nobody has looked at yet. */
  private def initial(d: PatternDetection, now: Long): PatternDecision =
    if (d.rule.isEmpty || d.settings.mode == "observe") PatternDecision(Observed, now, Fabric)
    else if (d.settings.mode == "autonomous") PatternEngine.held(d).orElse(crowded(d, now)) match {
      case None         => PatternDecision(Active, now, Fabric, until = Some(now + d.settings.ruleTtlSeconds * 1000L))
      case Some(reason) => PatternDecision(Proposed, now, Fabric, note = Some(reason))
    }
    else PatternDecision(Proposed, now, Fabric)

  private def crowded(d: PatternDetection, now: Long): Option[String] =
    Option.when(of(d.routeId).count(_.state(now) == Active) >= settings.maxActivePerRoute)(
      s"${settings.maxActivePerRoute} rules are already in force on this route"
    )

  private def show(view: PatternView): Unit = {
    views.put(view.id, view)
    index()
  }

  private def index(): Unit =
    rules = views.values.filter(_.decision.state == Active).toSeq.groupBy(_.detection.routeId)

  private def save(d: PatternDetection): Future[Unit] = {
    views.get(d.id).foreach(v => show(v.copy(detection = d)))
    store.hset(detectionsKey, d.id, Json.stringify(d.json))
  }

  private def decided(id: String, decision: PatternDecision): Future[Unit] =
    store.hset(decisionsKey, id, Json.stringify(decision.json)).flatMap(_ => refresh())

  /** Rebuilds this node's view, and forgets what was last seen a week ago. */
  def refresh(): Future[Unit] = {
    val now = clock()
    for {
      detections <- store.hgetall(detectionsKey)
      decisions  <- if (detections.isEmpty) Future.successful(Map.empty[String, String]) else store.hgetall(decisionsKey)
      all         = detections.toSeq.flatMap { case (id, raw) =>
                      for {
                        detection <- Try(Json.parse(raw)).toOption.flatMap(PatternDetection.read)
                        // written just after the detection: one without it yet is not shown before the next tick
                        decision  <- decisions.get(id).flatMap(d => Try(Json.parse(d)).toOption).flatMap(PatternDecision.read)
                      } yield PatternView(detection, decision)
                    }
      (old, live) = all.partition(v => v.state(now) != Active && v.detection.lastSeen < now - settings.retentionMillis)
      kept        = live.sortBy(v => (if (v.state(now) == Active) 0 else 1, -v.detection.lastSeen)).take(settings.maxDetections)
      gone        = old.map(_.id) ++ live.map(_.id).diff(kept.map(_.id))
      _          <- if (gone.isEmpty) Future.unit else store.hdel(detectionsKey, gone).flatMap(_ => store.hdel(decisionsKey, gone))
    } yield {
      views.keySet.toSeq.diff(kept.map(_.id)).foreach(views.remove)
      kept.foreach(v => views.put(v.id, v))
      index()
    }
  }

  // ---------------------------------------------------------------------------------------------
  // what people read and decide
  // ---------------------------------------------------------------------------------------------

  def all: Seq[PatternView] = views.values.toSeq.sortBy(-_.detection.lastSeen)

  def get(id: String): Option[PatternView] = views.get(id)

  def hitsOf(id: String): Future[Long] =
    store.get(hitsKey(id)).map(_.flatMap(_.toLongOption).getOrElse(0L) + hits.get(id).map(_.sum).getOrElse(0L)).recover { case _ => 0L }

  def jsonOf(shown: Seq[PatternView]): Future[JsArray] = {
    val now = clock()
    // only a detection whose rule was in force at some point has hits to read
    Future.sequence(shown.map(v => (if (v.decision.until.isDefined) hitsOf(v.id) else Future.successful(0L)).map(v.json(now, _)))).map(JsArray(_))
  }

  /** What a person does with a detection. The answer says why when it cannot be done. */
  def decide(id: String, action: String, by: String, ttlSeconds: Option[Long], note: Option[String] = None): Future[Either[String, PatternView]] = {
    val now = clock()
    refresh().flatMap { _ =>
      views.get(id) match {
        case None       => Future.successful(Left("no such attack pattern, or it has not been seen for a week"))
        case Some(view) =>
          val state = view.state(now)
          val ttl   = ttlSeconds.filter(_ > 0L).getOrElse(view.detection.settings.ruleTtlSeconds).min(PatternEngine.MaxTtlSeconds) * 1000L
          // the end of the rule stays written once it is over: its hits are read on it
          val next  = action match {
            case "approve" if view.detection.rule.isEmpty => Left("there is no rule to put in force on this pattern")
            case "approve" if state == Active             => Left("its rule is already in force")
            case "approve"                                => Right(PatternDecision(Active, now, by, Some(now + ttl), note))
            case "extend" if state != Active              => Left("its rule is not in force")
            case "extend"                                 => Right(view.decision.copy(at = now, by = by, until = Some(math.max(now, view.decision.until.getOrElse(now)) + ttl), note = note))
            case "stop" if state != Active                => Left("its rule is not in force")
            case "stop"                                   => Right(PatternDecision(Stopped, now, by, Some(now), note))
            case "dismiss"                                => Right(PatternDecision(Dismissed, now, by, view.decision.until.map(math.min(_, now)), note))
            case other                                    => Left(s"unknown action '$other': approve, extend, stop or dismiss")
          }
          next match {
            case Left(error)     => Future.successful(Left(error))
            case Right(decision) => decided(id, decision).map(_ => Right(PatternView(view.detection, decision)))
          }
      }
    }
  }

  /** Asks an advisor again, the one of the route when none is named. Its answer changes no decision already taken. */
  def ask(id: String, advisorId: Option[String]): Future[Either[String, PatternView]] =
    refresh().flatMap { _ =>
      (views.get(id), advisorId.orElse(views.get(id).flatMap(_.detection.settings.advisor)).flatMap(advisors)) match {
        case (None, _)                    => Future.successful(Left("no such attack pattern"))
        case (_, None)                    => Future.successful(Left("no threat advisor is chosen for this route"))
        case (Some(view), Some(advisor)) =>
          advising.ask(advisor, view.detection).flatMap { advice =>
            val updated = views.get(id).map(_.detection).getOrElse(view.detection).copy(advice = Some(advice))
            save(updated).map(_ => Right(view.copy(detection = updated)))
          }
      }
    }

  def status: JsObject = {
    val now = clock()
    Json.obj(
      "window_seconds" -> settings.windowMillis / 1000L,
      "last_analysis"  -> lastAnalysis,
      "last_error"     -> lastError,
      "detections"     -> views.size,
      "active_rules"   -> views.values.count(_.state(now) == Active)
    )
  }
}

object PatternEngine {

  /**
   * The same attack on the same route has the same id wherever it is found: two nodes that analyse at
   * once, their clocks a minute apart, write one detection and not two.
   */
  def idOf(routeId: String, pattern: Pattern): String = {
    val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(s"$routeId|${Json.stringify(pattern.json)}".getBytes("UTF-8"))
    s"pattern_${bytes.take(12).map(b => f"$b%02x").mkString}"
  }

  /** A rule is temporary: nobody puts one in force for longer than this at once. */
  val MaxTtlSeconds: Long = 7L * 24L * 3600L

  /**
   * Why a rule is not put in force on its own, in autonomous mode.
   *
   * The bars are higher than for a proposal, and one of them is not about numbers: something in the
   * traffic must be hostile in itself, or the advisor must have said it is an attack.
   */
  def held(d: PatternDetection): Option[String] = d.rule match {
    case None                                                          => Some("no rule passed the replay")
    case Some(_) if d.advice.exists(_.doubts)                          => Some("the threat advisor does not think this is an attack")
    case Some(_) if !d.hostile && !d.advice.exists(_.confirmed)        => Some("nothing in this traffic is hostile in itself, and no advisor confirmed it")
    case Some(_) if d.score < 80                                       => Some(s"a score of ${d.score} is under the 80 it takes without a person")
    case Some(r) if r.coverage < 0.9                                   => Some("the rule covers less than 90% of the attack")
    case Some(r) if r.past.collateral > d.settings.detector.maxCollateral / 5.0 => Some("the rule may have touched too much of the past traffic to go without a person")
    case _                                                             => None
  }
}
