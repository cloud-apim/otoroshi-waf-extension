package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.it.StudioApiClient.*
import com.cloud.apim.otoroshi.extensions.waf.patterns.PatternAdvisors
import com.cloud.apim.otoroshi.extensions.waf.security.IdentityRef
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute, PluginIndex}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.workflow.{WorkflowError, WorkflowFunction, WorkflowRun}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.*
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * BEH-7, BEH-8 and OPS-8 through a real gateway: an attack from forty addresses is seen by what its
 * requests share, a person puts the rule in force from the studio api, the attack is refused and the
 * others are not, nobody is banned for it, and stopping the rule stops it.
 *
 * The engine runs on its own clock in the gateway. Here it is told that ten minutes went by, so a
 * window of usual traffic becomes the past without waiting for it.
 */
class PatternsIT extends munit.FunSuite {

  override val munitTimeout = 5.minutes

  private def ext      = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get
  private def mod      = ext.security
  private def engine   = mod.patterns

  private val teamA    = Key("patterns-team-a")
  private val teamB    = Key("patterns-team-b")
  private val reader   = Key("patterns-reader")

  private var backend: TestBackend = null
  private var routeA: NgRoute      = null
  private var routeB: NgRoute      = null
  private var policyId: String     = ""

  // the routes carry their own guards, to learn in minutes: the table takes them all the same, and adds nothing
  private val nothing = CloudApimSecuritySuitePresetConfig(gate = false, bots = false, reputation = false, waf = false, response = false)
  private val table   = CloudApimSecuritySuiteGlobalPresetConfig(
    Seq(rule("ws_pa", "patterns-a").copy(preset = nothing), rule("ws_pb", "patterns-b").copy(preset = nothing)),
    skipProtectedRoutes = false
  )

  private val guards: Seq[NgPluginInstance] = Seq(
    NgPluginInstance(
      plugin = NgPluginHelper.pluginId[CloudApimPatternGuard],
      config = NgPluginInstanceConfig(
        CloudApimPatternGuardConfig(sensitivity = "high", learningHours = 0.0, fingerprintHeader = Some("X-JA4")).json.as[JsObject]
      ),
      pluginIndex = PluginIndex(validateAccess = 2.5.some, transformResponse = 5.0.some).some
    )
  )

  override def beforeAll(): Unit = {
    Gateway.theTable.acquire()
    createKey(teamA, teamRights("team-a"))
    createKey(teamB, teamRights("team-b"))
    createKey(reader, teamRights("team-a", write = false))
    policyId = s"threat-policy_beh7_${java.util.UUID.randomUUID().toString.take(8)}"
    val created  = Gateway.post(
      "/apis/waf.extensions.cloud-apim.com/v1/threat-policies",
      Json.obj("id" -> policyId, "name" -> "beh7-it", "enabled" -> true, "dry_run" -> false, "tiers" -> Json.arr(Json.obj("min_score" -> 70, "action" -> "deny")))
    )
    assert(created.status < 300, created.body)
    Await.result(mod.syncStates(), 30.seconds)
    val response = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[CloudApimThreatResponse],
      config = NgPluginInstanceConfig(Json.obj("policy" -> policyId)),
      pluginIndex = PluginIndex(transformRequest = 900.0.some).some
    )
    backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    routeA = Gateway.createRoute("patterns-a", backend.port, guards :+ response, tags = Seq("patterns-a"), location = of("team-a"))
    routeB = Gateway.createRoute("patterns-b", backend.port, guards :+ response, tags = Seq("patterns-b"), location = of("team-b"))
    Await.result(ext.studio.writeTable(table, Some(true)), 10.seconds)
  }

  override def afterAll(): Unit = {
    try {
      Await.result(ext.studio.writeTable(CloudApimSecuritySuiteGlobalPresetConfig(Seq.empty), Some(false)), 10.seconds)
      Seq(routeA, routeB).filter(_ != null).foreach(Gateway.deleteRoute)
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/threat-policies/$policyId")
      Seq(teamA, teamB, reader).foreach(deleteKey)
      if (backend != null) backend.stop()
    } finally Gateway.theTable.release()
  }

  private def browser(route: NgRoute, i: Int): WSResponse =
    Gateway.call(route, headers = Seq("X-Forwarded-For" -> s"203.0.113.${i % 30}", "User-Agent" -> "Mozilla/5.0 Chrome/140", "X-JA4" -> "t13d1516h2_browser"))

  private def attacker(route: NgRoute, i: Int): WSResponse =
    Gateway.call(route, path = "/login", method = "POST", body = Some(ByteString("{}")), contentType = "application/json",
      headers = Seq("X-Forwarded-For" -> s"192.0.2.${i % 40}", "User-Agent" -> "Mozilla/5.0 Chrome/140", "X-JA4" -> "t13i1910h1_script"))

  /** A window of usual traffic becomes the past, then the attack comes in the same one. */
  private def attacked(route: NgRoute): Unit = {
    val step = engine.settings.windowMillis
    // the whole of it must fit in one window
    val left = step - System.currentTimeMillis() % step
    if (left < 40000L) Thread.sleep(left + 500L)
    (1 to 60).foreach(i => assertEquals(browser(route, i).status, 200))
    val now  = System.currentTimeMillis()
    Await.result(engine.publish(now), 30.seconds)
    Await.result(engine.fold((now / step + 1) * step + engine.settings.settleMillis + 1000L), 30.seconds)
    (1 to 240).foreach(i => assertEquals(attacker(route, i).status, 200))
    Await.result(engine.publish(System.currentTimeMillis()), 30.seconds)
    Await.result(engine.analyse(System.currentTimeMillis()), 30.seconds)
    Await.result(engine.refresh(), 30.seconds)
  }

  private def patterns(key: Key, ws: String): Seq[JsObject] = {
    val res = get(key, s"/workspaces/$ws/patterns")
    assertEquals(res.status, 200, res.body)
    (res.json \ "patterns").as[Seq[JsObject]]
  }

  test("a distributed attack is detected, refused once approved from the studio, and let go once stopped") {
    attacked(routeA)
    val found = patterns(teamA, "ws_pa")
    assertEquals(found.size, 1, found.map(f => (f \ "label").as[String]))
    val p     = found.head
    val id    = (p \ "id").as[String]
    assertEquals((p \ "state").as[String], "proposed")
    assertEquals((p \ "pattern").as[JsObject] - "network", Json.obj(
      "tls" -> "t13i1910h1_script", "user_agent" -> "Mozilla/5.0 Chrome/140", "method" -> "POST", "path" -> "/login"
    ))
    assertEquals((p \ "stats" \ "requests").as[Long], 240L)
    assertEquals((p \ "stats" \ "expected").as[Long], 0L)
    assert((p \ "samples").as[Seq[String]].forall(_.startsWith("192.0.2.")), p \ "samples")
    assertEquals(attacker(routeA, 1).status, 200, "a proposal refuses nothing")

    assertEquals(patterns(teamB, "ws_pb"), Seq.empty, "another workspace does not see it")
    // the list of the whole gateway, for an admin of its tenant and for one of another
    val stranger = Key("patterns-stranger")
    createKey(stranger, Json.arr(Json.obj("tenant" -> "elsewhere:rw", "teams" -> Json.arr("*:rw"))))
    try {
      Gateway.await(Gateway.instance.env.proxyState.sync()(using Gateway.ec))
      def listed(key: Key, tenant: String) =
        (send(key, "GET", "/api/extensions/cloud-apim/extensions/waf/security/_patterns", JsNull, "Otoroshi-Tenant" -> tenant).json \ "patterns")
          .as[Seq[JsObject]]
          .map(f => (f \ "id").as[String])
      assert(listed(superKey, "default").contains(id))
      assertEquals(listed(stranger, "elsewhere"), Seq.empty)
    } finally deleteKey(stranger)
    assertEquals(send(teamB, "POST", s"/workspaces/ws_pb/patterns/$id/_decide", Json.obj("action" -> "approve")).status, 404)
    assertEquals(send(reader, "POST", s"/workspaces/ws_pa/patterns/$id/_decide", Json.obj("action" -> "approve")).status, 403)
    assertEquals(send(teamA, "POST", s"/workspaces/ws_pa/patterns/$id/_decide", Json.obj("action" -> "obliterate")).status, 400)
    assertEquals(send(teamA, "POST", s"/workspaces/ws_pa/patterns/$id/_decide", Json.obj("action" -> "stop")).status, 409)

    val done  = send(teamA, "POST", s"/workspaces/ws_pa/patterns/$id/_decide", Json.obj("action" -> "approve", "duration_seconds" -> 600))
    assertEquals((done.status, (done.json \ "state").asOpt[String]), (200, Some("active")), done.body)
    (1 to 40).foreach(i => assertEquals(attacker(routeA, i).status, 403))
    (1 to 10).foreach(i => assertEquals(browser(routeA, i).status, 200, "same browser name, another fingerprint"))
    assertEquals(browser(routeB, 1).status, 200)

    // what a temporary rule refuses must not become a ban that outlives it
    (1 to 40).map(i => IdentityRef("ip", s"192.0.2.${i % 40}")).foreach { ref =>
      assertEquals(Await.result(mod.ledger.scoreOf(ref), 10.seconds), 0L, ref.key)
      assert(mod.bans.check(ref).isEmpty, ref.key)
    }
    assert(Await.result(engine.hitsOf(id), 10.seconds) >= 40L)

    assertEquals(send(teamA, "POST", s"/workspaces/ws_pa/patterns/$id/_decide", Json.obj("action" -> "stop")).status, 200)
    assertEquals(attacker(routeA, 1).status, 200)
  }

  private def advisorTest(advisor: JsObject): JsValue = {
    val res = send(superKey, "POST", "/api/extensions/cloud-apim/extensions/waf/security/_advisor_test", Json.obj("advisor" -> (Json.obj("id" -> "threat-advisor_it", "name" -> "it") ++ advisor)))
    assertEquals(res.status, 200, res.body)
    res.json
  }

  test("an advisor read from the admin api and saved as it was read is the same advisor") {
    val path   = "/apis/waf.extensions.cloud-apim.com/v1/threat-advisors"
    val id     = "threat-advisor_roundtrip"
    val asked  = Json.obj("id" -> id, "name" -> "it", "type" -> "chat-http", "url" -> "http://127.0.0.1:1/v1/chat/completions")
    try {
      assert(Gateway.post(path, asked).status < 300)
      // what the backoffice and the studio do: read it, change a field, send it all back
      val read = Gateway.await(Gateway.admin(s"$path/$id").get()).json.as[JsObject]
      val put  = Gateway.await(Gateway.admin(s"$path/$id").put(Json.stringify(read ++ Json.obj("name" -> "renamed"))))
      assert(put.status < 300, put.body)
      val back = Gateway.await(Gateway.admin(s"$path/$id").get()).json
      assertEquals(((back \ "name").as[String], (back \ "type").as[String]), ("renamed", "chat-http"))
    } finally Gateway.delete(s"$path/$id")
  }

  test("an advisor is asked over http, as a decision model or as an LLM") {
    val chat     = new TestBackend(responseBody = ByteString(Json.stringify(Json.obj("model" -> "m", "choices" -> Json.arr(
      Json.obj("message" -> Json.obj("role" -> "assistant", "content" -> """{"attack":0.97,"kind":"vulnerability_scan","explanation":"Looks for WordPress."}"""))
    )))))(using Gateway.system, Gateway.mat, Gateway.ec)
    val decision = new TestBackend(responseBody = ByteString("""{"model":"d","answers":{"attack":{"type":"noul","noul":0.12},"kind":{"type":"choice","choice":"legitimate"}}}"""))(using Gateway.system, Gateway.mat, Gateway.ec)
    val broken   = new TestBackend(status = 500)(using Gateway.system, Gateway.mat, Gateway.ec)
    try {
      val said = advisorTest(Json.obj("type" -> "chat-http", "url" -> s"http://127.0.0.1:${chat.port}/v1/chat/completions"))
      assertEquals(((said \ "done").as[Boolean], (said \ "advice" \ "explanation").as[String]), (true, "Looks for WordPress."))
      val no   = advisorTest(Json.obj("type" -> "decision-http", "url" -> s"http://127.0.0.1:${decision.port}/v1/systemone"))
      assertEquals(((no \ "done").as[Boolean], (no \ "advice" \ "probability").as[Double]), (false, 0.12))
      val down = advisorTest(Json.obj("type" -> "chat-http", "url" -> s"http://127.0.0.1:${broken.port}/"))
      assert((down \ "error").as[String].contains("500"), down)
    } finally Seq(chat, decision, broken).foreach(_.stop())
  }

  test("an advisor is called in process, by the name the LLM extension registers") {
    val asked = new AtomicReference[JsObject]()
    val name  = PatternAdvisors.DecisionFunction
    val none  = advisorTest(Json.obj("type" -> "decision-model", "ref" -> "decision-model_1"))
    assert((none \ "error").as[String].contains("not installed"), none)
    WorkflowFunction.registerFunction(name, new WorkflowFunction {
      override def callWithRun(args: JsObject)(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
        asked.set(args)
        Future.successful(Right(Json.obj("model" -> "jev", "answers" -> Json.obj("attack" -> Json.obj("type" -> "noul", "noul" -> 0.9)))))
      }
    })
    try {
      val yes = advisorTest(Json.obj("type" -> "decision-model", "ref" -> "decision-model_1"))
      assertEquals(((yes \ "done").as[Boolean], (yes \ "advice" \ "model").as[String]), (true, "jev"))
      assertEquals((asked.get() \ "provider").as[String], "decision-model_1")
      assertEquals((asked.get() \ "payload" \ "questions" \ "attack" \ "type").as[String], "noul")
      WorkflowFunction.registerFunction(name, new WorkflowFunction {
        override def callWithRun(args: JsObject)(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] =
          Future.never
      })
      val late = advisorTest(Json.obj("type" -> "decision-model", "ref" -> "decision-model_1", "timeout_millis" -> 300))
      assert((late \ "error").as[String].contains("300 ms"), late)
    } finally WorkflowFunction.functions.remove(name)
  }
}
