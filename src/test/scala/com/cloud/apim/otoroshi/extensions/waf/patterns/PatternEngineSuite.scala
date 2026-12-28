package com.cloud.apim.otoroshi.extensions.waf.patterns

import com.cloud.apim.otoroshi.extensions.waf.entities.ThreatAdvisor
import com.cloud.apim.otoroshi.extensions.waf.security.{InMemorySharedStateStore, SharedStateStore}
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

/** BEH-7 and BEH-8 over time and across nodes: learning, detecting, deciding, expiring, and the advisor's say. */
class PatternEngineSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global

  private def await[A](f: Future[A]): A = Await.result(f, 20.seconds)

  private val minute = 60000L
  private val step   = 10L * minute

  private final class Clock(start: Long) {
    val now                = new AtomicLong(start)
    def apply(): Long      = now.get()
    def at(t: Long): Unit  = now.set(t)
  }

  private final class Node(name: String, store: SharedStateStore, clock: Clock, advice: Option[Double] = None) {
    val detected = new ConcurrentLinkedQueue[PatternView]()
    val asked    = new AtomicInteger(0)
    val advisor  = ThreatAdvisor(id = "advisor_1", name = "Advisor", ref = "decision-model_1")
    val advising = new PatternAdvising {
      override def ask(a: ThreatAdvisor, d: PatternDetection): Future[PatternAdvice] = {
        asked.incrementAndGet()
        Future.successful(PatternAdvice(a.id, a.name, clock(), probability = advice, confirmed = advice.exists(_ >= a.threshold)))
      }
    }
    val engine   = new PatternEngine(
      "test:patterns", name, store, EngineSettings(windowMillis = step),
      id => Option.when(id == advisor.id)(advisor), advising, v => { detected.add(v); () }, Logger("test"), () => clock()
    )
    def send(route: String, settings: PatternSettings, network: String, ua: String, method: String, path: String, status: Int, n: Int, ips: Int, prefix: String): Unit =
      (1 to n).foreach { i =>
        val key = PatternKeys.of(method, path, Some(ua), Some(network), None, tlsExpected = false)
        engine.collector.observe(route, s"name of $route", settings.json, key, Some("Some network"), s"$prefix.${i % ips}", path, verifiedBot = false, clock()).answer(status)
      }
  }

  private def settings(mode: String = "review", advisor: Option[String] = None): PatternSettings =
    PatternSettings(mode = mode, detector = DetectorSettings(learningWindows = 6), advisor = advisor)

  /** Whole windows of usual traffic, folded into the past, then the clock at two minutes into a new one. */
  private def learn(clock: Clock, nodes: Seq[Node], s: PatternSettings, windows: Int = 8): Unit = {
    (1 to windows).foreach { _ =>
      val start = clock() / step * step
      nodes.foreach { n =>
        n.send("route_1", s, "AS3215", "Chrome", "GET", "/", 200, 400, 90, "home")
        n.send("route_1", s, "AS3215", "Chrome", "POST", "/login", 200, 30, 25, "home")
      }
      clock.at(start + step + 2 * minute)
      nodes.foreach(n => await(n.engine.publish(clock())))
      nodes.foreach(n => await(n.engine.fold(clock())))
    }
  }

  private def attack(n: Node, s: PatternSettings, requests: Int = 2000): Unit =
    n.send("route_1", s, "AS14061", "python-requests/2.31", "POST", "/login", 401, requests, 400, "bad")

  private def analyse(n: Node, clock: Clock): Unit = {
    await(n.engine.publish(clock()))
    await(n.engine.analyse(clock()))
  }

  private def start: Long = System.currentTimeMillis() / step * step

  private val attackKey = PatternKeys.of("POST", "/login", Some("python-requests/2.31"), Some("AS14061"), None, tlsExpected = false)
  private val usualKey  = PatternKeys.of("POST", "/login", Some("Chrome"), Some("AS3215"), None, tlsExpected = false)

  test("an attack split over two nodes is one detection, proposed, and its approved rule is in force on both") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val (a, b)         = (new Node("a", store, clock), new Node("b", store, clock))
    learn(clock, Seq(a, b), settings())
    // neither node sees enough of it alone
    Seq(a, b).foreach(attack(_, settings(), 200))
    Seq(a, b).foreach(n => await(n.engine.publish(clock())))
    await(a.engine.analyse(clock()))
    assertEquals(a.detected.size, 1)
    val view           = a.engine.all.head
    assertEquals(view.state(clock()), PatternDecision.Proposed)
    assertEquals(view.detection.stats.requests, 400L)
    assertEquals(view.detection.networkName, Some("Some network"))
    assertEquals(a.engine.matching("route_1", attackKey, clock()), None, "a proposal refuses nothing")

    val approved       = await(b.engine.decide(view.id, "approve", "jane", None)).toOption.get
    assertEquals(approved.decision.until, Some(clock() + 3600000L))
    await(a.engine.refresh())
    Seq(a, b).foreach { n =>
      assertEquals(n.engine.matching("route_1", attackKey, clock()).map(_.id), Some(view.id))
      assertEquals(n.engine.matching("route_1", usualKey, clock()), None)
      assertEquals(n.engine.matching("route_2", attackKey, clock()), None)
      await(n.engine.publish(clock()))
    }
    assertEquals(await(a.engine.hitsOf(view.id)), 2L, "the hits of every node")
  }

  test("seeing it again updates the detection and announces nothing, and it is never learned") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock)
    learn(clock, Seq(a), settings())
    (1 to 4).foreach { _ =>
      attack(a, settings())
      analyse(a, clock)
      clock.at(clock() + step)
      await(a.engine.publish(clock()))
      await(a.engine.fold(clock()))
    }
    assertEquals(a.engine.all.size, 1)
    assertEquals(a.detected.size, 1)
    assertEquals(await(a.engine.historyOf("route_1", clock())).counts.get(attackKey), None)
  }

  test("a rule expires by itself, and one that is still needed is proposed again") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock)
    learn(clock, Seq(a), settings())
    attack(a, settings())
    analyse(a, clock)
    val id             = a.engine.all.head.id
    await(a.engine.decide(id, "approve", "jane", Some(120L)))
    clock.at(clock() + 121000L)
    assertEquals(a.engine.matching("route_1", attackKey, clock()), None)
    assertEquals(a.engine.get(id).get.state(clock()), PatternDecision.Expired)
    attack(a, settings())
    analyse(a, clock)
    assertEquals(a.engine.get(id).get.state(clock()), PatternDecision.Proposed)
    assertEquals(a.detected.size, 2, "someone is told again")
  }

  test("an attack that comes back after its rule was stopped is told again, and waits for someone even in autonomous mode") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock)
    val s              = settings("autonomous")
    learn(clock, Seq(a), s)
    attack(a, s)
    analyse(a, clock)
    val id             = a.engine.all.head.id
    assertEquals(a.engine.get(id).get.state(clock()), PatternDecision.Active)
    await(a.engine.decide(id, "stop", "jane", None))
    clock.at(clock() + step)
    attack(a, s)
    analyse(a, clock)
    assertEquals(a.engine.get(id).get.state(clock()), PatternDecision.Stopped, "the same wave: jane knows")
    assertEquals(a.detected.size, 1)
    clock.at(clock() + 12 * step)
    attack(a, s)
    analyse(a, clock)
    val back           = a.engine.get(id).get
    assertEquals(back.state(clock()), PatternDecision.Proposed)
    assert(back.decision.note.exists(_.contains("came back")), back.decision.note.toString)
    assertEquals(a.detected.size, 2)
    assertEquals(a.engine.matching("route_1", attackKey, clock()), None)
  }

  test("stop ends a rule at once, dismiss silences the pattern and lets it be learned") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock)
    learn(clock, Seq(a), settings())
    attack(a, settings())
    analyse(a, clock)
    val id             = a.engine.all.head.id
    assert(await(a.engine.decide(id, "stop", "jane", None)).isLeft, "nothing is in force")
    await(a.engine.decide(id, "approve", "jane", None))
    assert(await(a.engine.decide(id, "extend", "jane", Some(600L))).toOption.exists(_.decision.until.exists(_ > clock() + 3600000L)))
    await(a.engine.decide(id, "stop", "jane", None))
    assertEquals(a.engine.matching("route_1", attackKey, clock()), None)
    await(a.engine.decide(id, "dismiss", "jane", None, Some("our own load test")))
    attack(a, settings())
    analyse(a, clock)
    assertEquals(a.engine.all.map(_.state(clock())), Seq(PatternDecision.Dismissed))
    assertEquals(a.detected.size, 1)
    clock.at(clock() + step)
    await(a.engine.publish(clock()))
    await(a.engine.fold(clock()))
    assert(await(a.engine.historyOf("route_1", clock())).counts.contains(attackKey))
    assert(await(a.engine.decide("pattern_nope", "approve", "jane", None)).isLeft)
    assert(await(a.engine.decide(id, "explode", "jane", None)).isLeft)
  }

  test("autonomous puts a plain attack in force at once, observe never proposes anything") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock)
    learn(clock, Seq(a), settings("autonomous"))
    attack(a, settings("autonomous"))
    analyse(a, clock)
    assertEquals(a.engine.all.head.state(clock()), PatternDecision.Active)
    assertEquals(a.engine.all.head.decision.by, PatternDecision.Fabric)
    assert(a.engine.matching("route_1", attackKey, clock()).isDefined)

    val o              = new Node("o", new InMemorySharedStateStore(), new Clock(start))
    val clock2         = new Clock(start)
    val p              = new Node("p", new InMemorySharedStateStore(), clock2)
    assertEquals(o.engine.all, Seq.empty)
    learn(clock2, Seq(p), settings("observe"))
    attack(p, settings("observe"))
    analyse(p, clock2)
    assertEquals(p.engine.all.head.state(clock2()), PatternDecision.Observed)
    assertEquals(p.engine.matching("route_1", attackKey, clock2()), None)
  }

  test("an advisor that doubts holds an autonomous rule back, and is asked once") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock, advice = Some(0.1))
    val s              = settings("autonomous", advisor = Some("advisor_1"))
    learn(clock, Seq(a), s)
    attack(a, s)
    analyse(a, clock)
    analyse(a, clock)
    val view           = a.engine.all.head
    assertEquals(view.state(clock()), PatternDecision.Proposed)
    assert(view.decision.note.exists(_.contains("advisor")), view.decision.note)
    assertEquals(a.asked.get(), 1)
    val again          = await(a.engine.ask(view.id, None)).toOption.get
    assertEquals(again.detection.advice.flatMap(_.probability), Some(0.1))
    assertEquals(a.asked.get(), 2)
    assertEquals(a.engine.get(view.id).get.state(clock()), PatternDecision.Proposed, "an opinion decides nothing")
  }

  test("traffic with nothing hostile in it is not blocked without a person or an advisor") {
    val scraping = (n: Node, s: PatternSettings) => n.send("route_1", s, "AS14061", "Go-http-client/2.0", "GET", "/", 200, 9000, 400, "bad")
    val s        = settings("autonomous", advisor = Some("advisor_1"))
    val alone    = { val c = new Clock(start); (c, new Node("a", new InMemorySharedStateStore(), c)) }
    val advised  = { val c = new Clock(start); (c, new Node("a", new InMemorySharedStateStore(), c, advice = Some(0.95))) }
    learn(alone._1, Seq(alone._2), settings("autonomous"))
    scraping(alone._2, settings("autonomous"))
    analyse(alone._2, alone._1)
    assertEquals(alone._2.engine.all.map(_.state(alone._1())), Seq(PatternDecision.Proposed))
    learn(advised._1, Seq(advised._2), s)
    scraping(advised._2, s)
    analyse(advised._2, advised._1)
    assertEquals(advised._2.engine.all.map(_.state(advised._1())), Seq(PatternDecision.Active))
  }

  test("one node of the cluster analyses a given minute, and a window is learned once") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val nodes          = Seq(new Node("a", store, clock), new Node("b", store, clock))
    learn(clock, nodes, settings(), windows = 3)
    assertEquals(await(nodes.head.engine.historyOf("route_1", clock())).windows, 3)
    clock.at(clock() + step)
    await(Future.sequence(nodes.map(_.engine.tick())))
    assertEquals(nodes.count(_.engine.lastAnalysis > 0L), 1)
  }

  test("what is stored reads back the same") {
    val (clock, store) = (new Clock(start), new InMemorySharedStateStore())
    val a              = new Node("a", store, clock)
    learn(clock, Seq(a), settings())
    attack(a, settings())
    analyse(a, clock)
    val d              = a.engine.all.head.detection
    assertEquals(PatternDetection.read(Json.parse(Json.stringify(d.json))).map(_.json), Some(d.json))
    assertEquals(PatternSettings.read(settings("autonomous", Some("x")).json), settings("autonomous", Some("x")))
  }
}
