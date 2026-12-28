package com.cloud.apim.otoroshi.extensions.waf.it

import org.apache.pekko.util.ByteString
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.{ApikeyCalls, ConditionalPlugin}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.{CloudApimSecuritySuitePreset, CloudApimThreatResponse, CloudApimWaf}
import play.api.libs.json.{JsArray, JsValue, Json}

/**
 * Several WAF plugins on one call, through a real gateway: each runs its own config, on the request
 * and on the response, and keeps nothing of what the others found.
 */
class WafInstancesIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private var backend: TestBackend = null
  private var first: String        = ""
  private var second: String       = ""

  private def ext = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get

  private def wafConfig(rules: Seq[String], block: Boolean = true, inspectOutput: Boolean = false): String = Gateway.createWafConfig(
    Json.obj(
      "id"                  -> s"waf-config_${java.util.UUID.randomUUID().toString.take(8)}",
      "name"                -> "waf-instances-it",
      "description"         -> "",
      "enabled"             -> true,
      "block"               -> block,
      "inspect_input_body"  -> true,
      "inspect_output_body" -> inspectOutput,
      "rules"               -> rules
    )
  )

  private def denies(id: Int, needle: String, status: Int): Seq[String] =
    Seq("SecRuleEngine On", s"""SecRule ARGS:q "@streq $needle" "id:$id,phase:2,deny,status:$status,msg:'$needle'"""")

  // two configs that each refuse something the other lets through, with a status of its own
  override def beforeAll(): Unit = {
    backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    first = wafConfig(denies(9201, "first", 403))
    second = wafConfig(denies(9202, "second", 409))
  }

  override def afterAll(): Unit = {
    Gateway.deleteWafConfig(first)
    Gateway.deleteWafConfig(second)
    if (backend != null) backend.stop()
  }

  private def waf(ref: String, include: Seq[String] = Seq.empty) = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[CloudApimWaf],
    include = include,
    config = NgPluginInstanceConfig(Json.obj("ref" -> ref))
  )

  private def withRoute(name: String, plugins: Seq[NgPluginInstance], to: TestBackend = backend)(f: NgRoute => Unit): Unit = {
    val route = Gateway.createRoute(s"waf-instances-$name", to.port, plugins)
    try f(route)
    finally Gateway.deleteRoute(route)
  }

  private def statuses(route: NgRoute, path: String = "/", headers: Seq[(String, String)] = Seq.empty): Seq[Int] =
    Seq("first", "second", "neither").map(q => Gateway.call(route, s"$path?q=$q", headers = headers).status)

  private val eachItsOwn = Seq(403, 409, 200)

  test("two instances on a route each refuse what their own config refuses, whatever their order") {
    withRoute("order-a", Seq(waf(first), waf(second)))(route => assertEquals(statuses(route), eachItsOwn))
    withRoute("order-b", Seq(waf(second), waf(first)))(route => assertEquals(statuses(route), eachItsOwn))
  }

  test("the WAF of the preset and the one of the route both run") {
    val preset = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[CloudApimSecuritySuitePreset],
      config = NgPluginInstanceConfig(
        Json.obj("gate" -> false, "bots" -> false, "reputation" -> false, "response" -> false, "waf" -> true, "waf_config" -> first)
      )
    )
    withRoute("preset", Seq(preset, waf(second)))(route => assertEquals(statuses(route), eachItsOwn))
  }

  private def globalConfig() =
    Gateway.await(Gateway.instance.env.datastores.globalConfigDataStore.singleton()(using Gateway.ec, Gateway.instance.env))

  private def globalSlots(): JsArray = (globalConfig().plugins.config \ "ng").asOpt[JsArray].getOrElse(Json.arr())

  test("the WAF of the global plugins and the one of the route both run") {
    // it is in the global config, which other suites write as well
    Gateway.theTable.acquire()
    val before = globalSlots()

    def globals(slots: JsArray): Unit = {
      val gc = globalConfig()
      Gateway.await(
        Gateway.instance.env.datastores.globalConfigDataStore
          .set(gc.copy(plugins = gc.plugins.copy(config = gc.plugins.config.asObject ++ Json.obj("ng" -> slots))), None)(using Gateway.ec, Gateway.instance.env)
      )
      Thread.sleep(1500L)
    }

    try {
      // this path alone: every other suite goes through it meanwhile
      globals(before :+ waf(first, include = Seq("/waf-instances-global")).json)
      withRoute("global", Seq(waf(second)))(route => assertEquals(statuses(route, "/waf-instances-global"), eachItsOwn))
    } finally {
      globals(before)
      Gateway.theTable.release()
    }
  }

  test("the WAF of a plan and the one of the route both run") {
    // the plugins of a plan join the chain of the route once the consumer is known, which renumbers them all
    val (api, route) = TestApis.deploy(
      s"waf-instances-${java.util.UUID.randomUUID().toString.take(8)}",
      backend.port,
      Seq(TestApis.plan("guarded", "apikey", Seq(waf(second)))),
      flow = Seq(waf(first))
    )
    val (id, key)    = TestApis.subscribe(api, "guarded")
    try assertEquals(statuses(route, headers = TestApis.credentials(key)), eachItsOwn)
    finally {
      TestApis.unsubscribe(id, key)
      TestApis.undeploy(api)
    }
  }

  test("the WAF of an apikey and the one of the route both run") {
    // the apikey first runs its plugins in a chain of their own. Slots that are off put its WAF there
    // at the index the one of the route has in the whole chain, behind the global plugins
    val shift = Seq.fill(globalSlots().value.size)(waf(second).copy(enabled = false))
    withRoute("apikey", Seq(waf(first), NgPluginInstance(plugin = NgPluginHelper.pluginId[ApikeyCalls]))) { route =>
      val clientId = s"waf-instances-${java.util.UUID.randomUUID().toString.take(8)}"
      val created  = Gateway.post(
        "/api/apikeys",
        Json.obj(
          "clientId"           -> clientId,
          "clientSecret"       -> "secret",
          "clientName"         -> clientId,
          "authorizedEntities" -> Json.arr(s"route_${route.id}"),
          "enabled"            -> true,
          "plugins"            -> Json.obj("overrides" -> false, "plugins" -> JsArray((shift :+ waf(second)).map(_.json)))
        )
      )
      assert(created.status < 300, created.body)
      Thread.sleep(1500L)
      try assertEquals(statuses(route, headers = Seq("Otoroshi-Client-Id" -> clientId, "Otoroshi-Client-Secret" -> "secret")), eachItsOwn)
      finally Gateway.delete(s"/api/apikeys/$clientId")
    }
  }

  test("on the response too, each runs its own rules, and only them") {
    def onResponse(id: Int, needle: String, status: Int) = wafConfig(
      Seq("SecRuleEngine On", s"""SecRule RESPONSE_BODY "@contains $needle" "id:$id,phase:4,deny,status:$status""""),
      inspectOutput = true
    )
    val a       = onResponse(9203, "FIRSTLEAK", 502)
    val b       = onResponse(9204, "SECONDLEAK", 504)
    val answers = Seq("FIRSTLEAK", "SECONDLEAK", "nothing").map(body => new TestBackend(responseBody = ByteString(s"""{"data":"$body"}"""))(using Gateway.system, Gateway.mat, Gateway.ec))
    try {
      val seen = answers.zipWithIndex.map { case (answer, i) =>
        var status = 0
        withRoute(s"response-$i", Seq(waf(a), waf(b)), answer)(route => status = Gateway.call(route).status)
        status
      }
      assertEquals(seen, Seq(502, 504, 200))
    } finally {
      answers.foreach(_.stop())
      Gateway.deleteWafConfig(a); Gateway.deleteWafConfig(b)
    }
  }

  test("a WAF that a conditional plugin only runs on the response still inspects it") {
    val leak   = wafConfig(Seq("SecRuleEngine On", """SecRule RESPONSE_BODY "@contains LEAK" "id:9209,phase:4,deny,status:502""""), inspectOutput = true)
    val answer = new TestBackend(responseBody = ByteString("""{"data":"LEAK"}"""))(using Gateway.system, Gateway.mat, Gateway.ec)
    // nothing has a status before the backend answers
    val onOk   = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[ConditionalPlugin],
      config = NgPluginInstanceConfig(
        Json.obj(
          "predicates"    -> Json.arr(Json.obj("path" -> "$.otoroshi_response.status", "value" -> 200)),
          "plugin_id"     -> NgPluginHelper.pluginId[CloudApimWaf],
          "plugin_config" -> Json.obj("ref" -> leak)
        )
      )
    )
    try withRoute("conditional", Seq(onOk, waf(second)), answer)(route => assertEquals(statuses(route), Seq(502, 409, 502)))
    finally {
      answer.stop()
      Gateway.deleteWafConfig(leak)
    }
  }

  test("a transaction goes from the request to the response of its own instance, and never to another one") {
    // the request half leaves a mark, the response half refuses on it, with the same variable in both
    def marks(id: Int, needle: String, status: Int) = wafConfig(
      Seq(
        "SecRuleEngine On",
        s"""SecRule ARGS:q "@streq $needle" "id:$id,phase:1,pass,nolog,setvar:tx.mark=+1"""",
        s"""SecRule TX:mark "@eq 1" "id:${id + 1},phase:3,deny,status:$status""""
      )
    )
    val a = marks(9210, "first", 502)
    val b = marks(9220, "second", 504)
    try {
      withRoute("tx", Seq(waf(a), waf(b)))(route => assertEquals(statuses(route), Seq(502, 504, 200)))
      // twice the same config: with one transaction for both, the mark would be at 2 and never match
      withRoute("tx-same", Seq(waf(a), waf(a)))(route => assertEquals(statuses(route), Seq(502, 200, 200)))
    } finally {
      Gateway.deleteWafConfig(a); Gateway.deleteWafConfig(b)
    }
  }

  test("a body goes whole through two instances that read it, and a refusal of the second keeps it from the backend") {
    def onBody(id: Int, needle: String, status: Int) =
      wafConfig(Seq("SecRuleEngine On", s"""SecRule REQUEST_BODY "@contains $needle" "id:$id,phase:2,deny,status:$status""""))
    val a      = onBody(9205, "FIRSTMARKER", 403)
    val b      = onBody(9206, "SECONDMARKER", 409)
    val target = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    try
      withRoute("body", Seq(waf(a), waf(b)), target) { route =>
        def send(needle: String) = Gateway.call(route, "/", "POST", Some(ByteString(needle + "x" * 300000)), "text/plain").status
        assertEquals(Seq(send("FIRSTMARKER"), send("SECONDMARKER")), Seq(403, 409))
        assertEquals(target.calls.get(), 0L)
        assertEquals(send("clean"), 200)
        assertEquals(target.received.get(), 300005L)
      }
    finally {
      Gateway.deleteWafConfig(a); Gateway.deleteWafConfig(b); target.stop()
    }
  }

  test("one instance that cannot run refuses the request, whatever the others can do") {
    val broken = wafConfig(Seq("SecRuleEngine On", """SecRule ARGS "@contains x" "id:10,phase:2,deny"""))
    try {
      withRoute("broken-a", Seq(waf(broken), waf(second)))(route => assertEquals(Gateway.call(route).status, 503))
      withRoute("broken-b", Seq(waf(second), waf(broken)))(route => assertEquals(Gateway.call(route).status, 503))
    } finally Gateway.deleteWafConfig(broken)
  }

  test("each instance brings its own match to the threat score, once, and counts in its own learning window") {
    val policies = "/apis/waf.extensions.cloud-apim.com/v1/threat-policies"
    val policy   = s"threat-policy_${java.util.UUID.randomUUID().toString.take(8)}"
    val created  = Gateway.post(
      policies,
      Json.obj(
        "id" -> policy, "name" -> policy, "description" -> "", "enabled" -> true, "dry_run" -> true,
        "tiers" -> Json.arr(Json.obj("min_score" -> 1, "action" -> "log"))
      )
    )
    assert(created.status < 300, created.body)
    // the learning window reads what matched from the log data
    def matches(id: Int) = wafConfig(
      Seq(
        "SecRuleEngine On",
        s"""SecRule ARGS:probe "@rx ^1$$" "id:$id,phase:1,deny,status:403,log,msg:'probe',logdata:'Matched Data: %{MATCHED_VAR} found within %{MATCHED_VAR_NAME}: %{MATCHED_VAR}'""""
      ),
      block = false
    )
    val a        = matches(9207)
    val b        = matches(9208)
    val response = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[CloudApimThreatResponse],
      config = NgPluginInstanceConfig(Json.obj("policy" -> policy))
    )
    def window(ref: String): (Long, Long, Long) = {
      val run = Gateway.await(ext.learning.report(ref)).toOption.get.run
      (run.requests, run.matched, run.wouldBlock)
    }
    try
      withRoute("score", Seq(waf(a), waf(b), waf(b), response)) { route =>
        Seq(a, b).foreach(ref => Gateway.await(ext.learning.aggregator.start(ref)))
        val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, "/?probe=1"))
        assertEquals(res.status, 200)
        val signals       = EmittedEvents
          .ofType(events, "CloudApimSecurityEvent")
          .filter(e => (e \ "event" \ "category").as[String] == "threat")
          .flatMap(e => (e \ "threat" \ "signals").as[Seq[JsValue]])
          .map(s => (s \ "detail").as[String])
        assertEquals(signals.map(d => Seq("9207", "9208").filter(d.contains)), Seq(Seq("9207"), Seq("9208"), Seq("9208")))
        // a window counts requests: the config that runs twice has still seen one
        assertEquals(Seq(a, b).map(window), Seq((1L, 1L, 1L), (1L, 1L, 1L)))
      }
    finally {
      Seq(a, b).foreach(ref => Gateway.await(ext.learning.aggregator.discard(ref)))
      Gateway.deleteWafConfig(a); Gateway.deleteWafConfig(b)
      Gateway.delete(s"$policies/$policy")
    }
  }
}
