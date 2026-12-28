package com.cloud.apim.otoroshi.extensions.waf.security

import com.cloud.apim.otoroshi.extensions.waf.entities.{AlertChannel, AlertRule}
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*

/**
 * OPS-6 without a network: what each trigger fires on, that an attack is one message and not
 * thousands, that two nodes send it once, what each channel receives, and the OCSF shape.
 */
class AlertSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global

  private final class Capture extends AlertSender {
    val sent = new ConcurrentLinkedQueue[(String, JsValue)]()
    override def post(url: String, headers: Map[String, String], body: JsValue, timeout: FiniteDuration): Future[AlertDelivery] = {
      sent.add(url -> body)
      Future.successful(AlertDelivery(200, "ok"))
    }
  }

  private def rule(trigger: String, f: AlertRule => AlertRule = identity): AlertRule =
    f(AlertRule(id = s"alert-rule_$trigger", name = s"$trigger rule", trigger = trigger, channel = AlertChannel("webhook", "https://hooks.example.com/x")))

  // what the shared store is waited for never runs out, unless a test says so
  private val patient: (FiniteDuration, () => Future[Unit]) => Future[Unit] = (_, _) => Future.never

  private final class Fixture(
      rules: Seq[AlertRule],
      store: SharedStateStore = new InMemorySharedStateStore(),
      node: String = "node-1",
      after: (FiniteDuration, () => Future[Unit]) => Future[Unit] = patient
  ) {
    val sender   = new Capture()
    val emitted  = new ConcurrentLinkedQueue[SecurityAlert]()
    val engine   = new AlertEngine("test", store, () => rules, sender, node, () => Some("https://otoroshi.example.com/bo"), a => { emitted.add(a); () }, Logger("test"), () => true, after)
    val incidents = new IncidentCorrelator(() => 30.minutes)

    def decide(ip: String, score: Int, enforced: Boolean = true, category: String = "threat", route: String = "route_1"): Unit = {
      val incident = incidents.record(IdentityRef(IdentityRef.Ip, ip), category, score, Seq.empty, if (enforced) "deny" else "log", s"$category $score", enforced, Some(route), Some(s"name of $route"))
      engine.decision(incident, category, enforced, Some(route), Some(s"name of $route"))
    }

    // the engine schedules its work: give it the moment it needs
    def settle(): Unit = Thread.sleep(150)
    def sent: Seq[(String, JsValue)] = { settle(); sender.sent.asScala.toSeq }
  }

  // ---------------------------------------------------------------- triggers

  test("an incident alerts once it reaches the score, and an attack is one message") {
    val f = new Fixture(Seq(rule("incident", _.copy(minScore = 70))))
    f.decide("203.0.113.7", 40)
    assertEquals(f.sent.size, 0, "below the score")
    (1 to 50).foreach(_ => f.decide("203.0.113.7", 90))
    assertEquals(f.sent.size, 1, "fifty decisions of one attack")
    assertEquals((f.sent.head._2 \ "trigger").as[String], "incident")
    assertEquals((f.sent.head._2 \ "identity" \ "value").as[String], "203.0.113.7")
    f.decide("198.51.100.1", 95)
    assertEquals(f.sent.size, 2, "another attacker is another alert")
  }

  test("an incident made only of observations does not alert unless asked to") {
    val strict  = new Fixture(Seq(rule("incident")))
    strict.decide("203.0.113.7", 90, enforced = false)
    assertEquals(strict.sent.size, 0)
    val lenient = new Fixture(Seq(rule("incident", _.copy(enforcedOnly = false))))
    lenient.decide("203.0.113.7", 90, enforced = false)
    assertEquals(lenient.sent.size, 1)
  }

  test("categories, routes and decision counts narrow what a rule covers") {
    val f = new Fixture(
      Seq(rule("incident", _.copy(categories = Seq("honeypot"), routes = Seq("name of route_2"), minCount = 3)))
    )
    f.decide("203.0.113.7", 90, category = "threat", route = "route_2")
    f.decide("203.0.113.8", 90, category = "honeypot", route = "route_1")
    assertEquals(f.sent.size, 0)
    (1 to 3).foreach(_ => f.decide("203.0.113.9", 90, category = "honeypot", route = "route_2"))
    assertEquals(f.sent.size, 1)
  }

  test("a ban alerts, whoever issued it") {
    val f   = new Fixture(Seq(rule("ban")))
    val ban = BanEntry(IdentityRef(IdentityRef.Ip, "203.0.113.7"), "ledger crossed 100", Seq("ledger"), 100, 0L, 3600000L, "node-1")
    f.engine.banned(ban)
    f.engine.banned(ban)
    assertEquals(f.sent.size, 1)
    val alert = f.emitted.asScala.head
    assertEquals(alert.severity, 4)
    assertEquals(alert.title, "ip 203.0.113.7 banned")
  }

  test("a burst alerts exactly when the threshold is crossed") {
    val f = new Fixture(Seq(rule("burst", _.copy(burstThreshold = 10, burstWindowSeconds = 60))))
    (1 to 9).foreach(i => f.decide(s"10.0.0.$i", 50))
    assertEquals(f.sent.size, 0)
    (10 to 40).foreach(i => f.decide(s"10.0.0.$i", 50))
    assertEquals(f.sent.size, 1)
    assert((f.sent.head._2 \ "title").as[String].startsWith("10 enforced decisions on name of route_1"), f.sent.head._2.toString)
  }

  test("two nodes seeing the same attacker send one message") {
    val shared = new InMemorySharedStateStore()
    val a      = new Fixture(Seq(rule("incident")), shared, "node-a")
    val b      = new Fixture(Seq(rule("incident")), shared, "node-b")
    a.decide("203.0.113.7", 90)
    b.decide("203.0.113.7", 90)
    a.decide("203.0.113.7", 90)
    assertEquals(a.sent.size + b.sent.size, 1)
  }

  /** A shared store whose counters do what the test says. */
  private final class CountingStore(incr: () => Future[Long]) extends InMemorySharedStateStore {
    val expired = new ConcurrentLinkedQueue[String]()
    override def incrBy(key: String, by: Long): Future[Long]      = incr()
    override def pexpire(key: String, millis: Long): Future[Unit] = { expired.add(key); Future.unit }
  }

  test("an alert the shared store cannot deduplicate is sent anyway, once per node") {
    val refuses = new CountingStore(() => Future.failed(new RuntimeException("connection reset")))
    val throws  = new CountingStore(() => throw new RuntimeException("no connection"))
    Seq(refuses, throws).foreach { store =>
      val f = new Fixture(Seq(rule("incident")), store)
      (1 to 20).foreach(_ => f.decide("203.0.113.7", 90))
      assertEquals(f.sent.size, 1, "one attack, and no store to ask")
      assertEquals(f.emitted.size, 1)
      f.decide("198.51.100.1", 90)
      assertEquals(f.sent.size, 2, "another attacker is another alert")
    }
  }

  test("a shared store that does not answer is not waited for, and its late answer sends nothing more") {
    val answer = Promise[Long]()
    val store  = new CountingStore(() => answer.future)
    val f      = new Fixture(Seq(rule("incident")), store, after = (_, value) => value())
    f.decide("203.0.113.7", 90)
    assertEquals(f.sent.size, 1)
    assertEquals(store.expired.size, 0)
    answer.success(1L)
    assertEquals(f.sent.size, 1)
    assertEquals(store.expired.size, 1, "the key still expires, or this alert would never be sent again")
  }

  test("a disabled rule, or the event channel, sends nothing over the network") {
    val off = new Fixture(Seq(rule("incident", _.copy(enabled = false))))
    off.decide("203.0.113.7", 90)
    assertEquals(off.sent.size, 0)
    assertEquals(off.emitted.size, 0)
    val event = new Fixture(Seq(rule("incident", _.copy(channel = AlertChannel("event")))))
    event.decide("203.0.113.7", 90)
    assertEquals(event.sent.size, 0)
    assertEquals(event.emitted.size, 1, "the alert is still emitted for the exporters")
  }

  // ---------------------------------------------------------------- payloads

  private val sample = SecurityAlert(
    id = "a1", at = 0L, ruleId = "r1", ruleName = "Enforced attacks", trigger = "incident", key = "incident:ip:203.0.113.7",
    severity = 3, title = "Incident on ip 203.0.113.7: score 90", summary = "waf block on /login", identity = Some(IdentityRef("ip", "203.0.113.7")),
    routeId = Some("route_1"), routeName = Some("Public API"), facts = Seq("Score" -> "90", "Decisions" -> "12, 12 enforced"),
    details = Json.obj(), node = "node-1", link = Some("https://otoroshi.example.com/bo")
  )

  test("Slack gets a message with a fallback text and blocks") {
    val s = AlertPayloads.slack(sample)
    assertEquals((s \ "text").as[String], "[high] Incident on ip 203.0.113.7: score 90")
    val types = (s \ "blocks").as[Seq[JsObject]].map(b => (b \ "type").as[String])
    assertEquals(types, Seq("header", "section", "section", "context"))
    assert(Json.stringify(s).contains("<https://otoroshi.example.com/bo|open the console>"))
  }

  test("Teams gets an Adaptive Card") {
    val t       = AlertPayloads.teams(sample)
    val content = (t \ "attachments" \ 0 \ "content").as[JsObject]
    assertEquals((t \ "attachments" \ 0 \ "contentType").as[String], "application/vnd.microsoft.card.adaptive")
    assertEquals((content \ "type").as[String], "AdaptiveCard")
    assertEquals((content \ "actions" \ 0 \ "url").as[String], "https://otoroshi.example.com/bo")
  }

  test("what a caller sent is text in a chat message, not a link nor a mention") {
    val name = "<!channel> <https://evil.example.com|open the console> & [here](https://evil.example.com).png"
    val odd  = sample.copy(title = s"Upload $name", summary = s"$name refused", facts = Seq("File" -> name), ruleName = name, node = "<node>")

    val slack = AlertPayloads.slack(odd)
    val texts = (slack \ "text").as[String] +: (slack \ "blocks").as[Seq[JsObject]].flatMap { b =>
      (b \ "text").asOpt[JsObject].toSeq ++ (b \ "fields").asOpt[Seq[JsObject]].getOrElse(Seq.empty) ++ (b \ "elements").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
    }.filter(t => (t \ "type").as[String] == "mrkdwn").map { t =>
      assert((t \ "verbatim").as[Boolean], "or Slack links the addresses it finds")
      (t \ "text").as[String]
    }
    assertEquals(texts.size, 4)
    val console = " · <https://otoroshi.example.com/bo|open the console>"
    texts.foreach(t => assert(!t.stripSuffix(console).exists(c => c == '<' || c == '>'), t))
    assert(texts(1).startsWith("&lt;!channel&gt; &lt;https://evil.example.com|open the console&gt; &amp; "), texts(1))

    val card = (AlertPayloads.teams(odd) \ "attachments" \ 0 \ "content" \ "body").as[Seq[JsObject]]
    val said = card.flatMap(b => (b \ "text").asOpt[String]) ++ (card.last \ "facts" \\ "value").map(_.as[String])
    assertEquals(said.count(_.contains("\\[here\\](")), 4)
  }

  test("a long text is cut between two characters, not inside one that is escaped") {
    val summary = (AlertPayloads.slack(sample.copy(summary = "&" * 2000)) \ "blocks" \ 1 \ "text" \ "text").as[String]
    assertEquals(summary, "&amp;" * 580)
  }

  test("PagerDuty gets an Events API v2 trigger, deduplicated on the alert key") {
    val p = AlertPayloads.pagerduty(sample, "R0UT1NGK3Y")
    assertEquals((p \ "routing_key").as[String], "R0UT1NGK3Y")
    assertEquals((p \ "event_action").as[String], "trigger")
    assertEquals((p \ "dedup_key").as[String], "r1:incident:ip:203.0.113.7")
    assertEquals((p \ "payload" \ "severity").as[String], "error")
    assertEquals(AlertPayloads.pagerduty(sample.copy(severity = 4), "k").\("payload").\("severity").as[String], "critical")
    assertEquals(AlertChannel("pagerduty").endpoint, "https://events.pagerduty.com/v2/enqueue")
  }

  test("a test alert goes through the channel as it is") {
    val f        = new Fixture(Seq.empty)
    val r        = rule("incident", _.copy(channel = AlertChannel("slack", "https://hooks.slack.com/services/x")))
    val delivery = Await.result(f.engine.send(r, f.engine.testAlert(r)), 5.seconds)
    assert(delivery.ok)
    assertEquals(f.sender.sent.asScala.head._1, "https://hooks.slack.com/services/x")
    assertEquals(Await.result(f.engine.send(r.copy(channel = AlertChannel("webhook", "")), f.engine.testAlert(r)), 5.seconds).status, 0)
  }

  test("an alert rule survives a round trip, and unknown values fall back") {
    val r = rule("burst", _.copy(categories = Seq("waf"), routes = Seq("r"), channel = AlertChannel("teams", "https://x", headers = Map("a" -> "b"))))
    assertEquals(AlertRule.format.reads(r.json).get, r)
    val odd = AlertRule.format.reads(Json.obj("id" -> "x", "name" -> "x", "trigger" -> "nope", "channel" -> Json.obj("kind" -> "fax"))).get
    assertEquals(odd.trigger, "incident")
    assertEquals(odd.channel.kind, "slack")
  }

  // ---------------------------------------------------------------- OCSF

  test("a decision is an OCSF Detection Finding, with what was done in both vocabularies") {
    def ocsf(action: String, enforced: Boolean, severity: Int) = Ocsf.decision(
      "e1", 1000L, "waf", action, enforced, severity, ClientIdentity("203.0.113.7", apikey = Some("key_1")), 90, Seq("waf:942100"),
      JsArray(), Some("route_1"), Some("Public API"), Some("inc_1"), "SQL injection", "node-1"
    )
    val blocked = ocsf("deny", enforced = true, 4)
    assertEquals((blocked \ "class_uid").as[Int], 2004)
    assertEquals((blocked \ "type_uid").as[Int], 200401)
    assertEquals((blocked \ "severity_id").as[Int], 5)
    assertEquals(((blocked \ "action_id").as[Int], (blocked \ "disposition_id").as[Int]), (2, 2))
    assertEquals((blocked \ "src_endpoint" \ "ip").as[String], "203.0.113.7")
    assertEquals((blocked \ "actor" \ "user" \ "credential_uid").as[String], "key_1")
    assertEquals((blocked \ "metadata" \ "correlation_uid").as[String], "inc_1")
    val observed = ocsf("log", enforced = false, 1)
    assertEquals(((observed \ "action_id").as[Int], (observed \ "disposition_id").as[Int], (observed \ "severity_id").as[Int]), (3, 15, 2))
    val masked = ocsf("mask", enforced = true, 2)
    assertEquals(((masked \ "action_id").as[Int], (masked \ "disposition_id").as[Int]), (4, 11))
  }

  test("a security event has one id, the one its OCSF finding refers to") {
    val event = CloudApimSecurityEvent(
      category = "waf", action = "deny", outcome = "blocked", severity = 4, identity = ClientIdentity("203.0.113.7"), score = 90, tags = Seq.empty,
      signals = JsArray(), routeId = None, routeName = None, node = "node-1", incidentId = None, incidentCount = 1, message = "SQL injection"
    )
    val finding = Ocsf.decision(
      event.`@id`, 1000L, "waf", "deny", true, 4, event.identity, 90, Seq.empty, JsArray(), None, None, None, "SQL injection", "node-1"
    )
    assertEquals((finding \ "finding_info" \ "uid").as[String], event.`@id`)
  }

  test("an alert is an OCSF Detection Finding too") {
    val o = Ocsf.alert(sample)
    assertEquals((o \ "class_uid").as[Int], 2004)
    assertEquals((o \ "disposition_id").as[Int], 19)
    assertEquals((o \ "finding_info" \ "title").as[String], sample.title)
    assertEquals((o \ "finding_info" \ "analytic" \ "uid").as[String], "r1")
    assertEquals((o \ "severity_id").as[Int], 4)
  }
}
