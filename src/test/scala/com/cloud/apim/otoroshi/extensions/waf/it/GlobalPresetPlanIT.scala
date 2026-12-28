package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.security.{ClientIdentity, ThreatBus, ThreatSignal}
import org.apache.pekko.util.ByteString
import otoroshi.models.ApiKey
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgPlugins, NgPluginsWithOverride, NgRoute}
import otoroshi.next.plugins.api.{NgPluginHelper, NgPresetPluginContext}
import otoroshi.utils.TypedMap
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.*
import play.api.libs.json.{JsArray, JsObject, JsString, JsValue, Json}

/** The table of the global preset and the preset of a plan of an `Api`, through a real gateway. */
class GlobalPresetPlanIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private val entities = "/apis/waf.extensions.cloud-apim.com/v1"
  private val suffix   = java.util.UUID.randomUUID().toString.take(8)
  private val policyId = s"threat-policy_plan-$suffix"
  private val botsId   = s"bot-policy_plan-$suffix"

  private var backend: TestBackend = null
  private var waf: String          = ""

  private def studio = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.studio
  private def writeTable(rules: Seq[CloudApimSecuritySuiteGlobalRule]): Unit = {
    Gateway.await(studio.writeTable(CloudApimSecuritySuiteGlobalPresetConfig(rules), Some(rules.nonEmpty)))
    Thread.sleep(1500L)
  }

  override def beforeAll(): Unit = {
    // the table is in the global config, which other suites write as well
    Gateway.theTable.acquire()
    backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    // a match on ?probe=1, that does not block
    waf = Gateway.createWafConfig(
      Json.obj(
        "id"                  -> s"waf-config_plan-$suffix",
        "name"                -> "global-preset-plan-it",
        "description"         -> "",
        "enabled"             -> true,
        "block"               -> false,
        "inspect_input_body"  -> false,
        "inspect_output_body" -> false,
        "rules"               -> Seq("SecRuleEngine On", """SecRule ARGS:probe "@streq 1" "id:1000,phase:1,pass,msg:'probe'"""")
      )
    )
    // easy to recognise in the decisions: the built-in policy of the table has no tier at 1
    create("threat-policies", policyId, Json.obj("dry_run" -> true, "tiers" -> Json.arr(Json.obj("min_score" -> 1, "action" -> "log"))))
    create("bot-policies", botsId, Json.obj("rules" -> Json.arr(Json.obj("target" -> "*", "action" -> "monitor", "weight" -> 10))))
    Thread.sleep(2000L)
  }

  override def afterAll(): Unit =
    try {
      writeTable(Seq.empty)
      Gateway.deleteWafConfig(waf)
      Gateway.delete(s"$entities/threat-policies/$policyId")
      Gateway.delete(s"$entities/bot-policies/$botsId")
      if (backend != null) backend.stop()
    } finally Gateway.theTable.release()

  private def create(kind: String, id: String, body: JsObject): Unit = {
    val res = Gateway.post(s"$entities/$kind", Json.obj("id" -> id, "name" -> id, "description" -> "", "enabled" -> true) ++ body)
    if (res.status > 299) throw new RuntimeException(s"could not create $id: ${res.status} ${res.body}")
  }

  // other suites ban the test client meanwhile, so no gate anywhere
  private def protection(policy: Option[String]) = CloudApimSecuritySuitePresetConfig(
    gate = false,
    reputation = false,
    wafConfig = Some(waf),
    threatPolicy = policy,
    botPolicy = Some(botsId)
  )

  private def preset = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[CloudApimSecuritySuitePreset],
    config = NgPluginInstanceConfig(protection(Some(policyId)).json.as[JsObject])
  )

  // one rule per api, so that the table claims no route of another suite
  private def table(apis: String*): Unit = tableOf(protection(None), apis*)

  private def tableOf(protection: CloudApimSecuritySuitePresetConfig, apis: String*): Unit = writeTable(
    apis.map { id =>
      CloudApimSecuritySuiteGlobalRule(
        id = id,
        name = id,
        targets = Seq(CloudApimSecuritySuiteTarget(path = Some("$.groups"), value = JsString(s"Contains(virtual_group_for_$id)"))),
        preset = protection
      )
    }
  )

  private def decisions(route: NgRoute, headers: Seq[(String, String)] = Seq.empty): Seq[JsValue] = {
    val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, "/?probe=1", headers = headers))
    assertEquals(res.status, 200)
    EmittedEvents.ofType(events, "CloudApimSecurityEvent").filter(e => (e \ "event" \ "category").as[String] == "threat")
  }

  private def reasons(events: Seq[JsValue]): Seq[String] = events.map(e => (e \ "decision" \ "reason").as[String])

  private val byThePlan  = Seq("score 45 reached tier 1 (log)")
  private val byTheTable = Seq("score 45 reached tier 40 (log)")

  test("the table stands down on a call protected by its plan, as it does on a route that carries the preset") {
    val (own, ownRoute)   = TestApis.deploy(s"table-own-$suffix", backend.port, Seq(TestApis.plan("open", "keyless")), flow = Seq(preset))
    val (none, noneRoute) = TestApis.deploy(s"table-none-$suffix", backend.port, Seq(TestApis.plan("open", "keyless")))
    val (plan, planRoute) = TestApis.deploy(s"table-plan-$suffix", backend.port, Seq(TestApis.plan("open", "keyless", Seq(preset))))
    try {
      table(own.id, none.id, plan.id)
      assertEquals(reasons(decisions(ownRoute)), byThePlan)
      assertEquals(reasons(decisions(noneRoute)), byTheTable)
      assertEquals(reasons(decisions(planRoute)), byThePlan)

      // the bot guard runs for the table, then for the plan: what it says counts once
      val crawler = decisions(planRoute, Seq("User-Agent" -> "Mozilla/5.0 (compatible; GPTBot/1.2; +https://openai.com/gptbot)"))
      assertEquals(reasons(crawler), Seq("score 55 reached tier 1 (log)"))
      assertEquals(
        (crawler.head \ "threat" \ "signals").as[JsArray].value.map(s => (s \ "tag").as[String]).toSeq,
        Seq("bot:ai:gptbot", "waf:match")
      )
    } finally Seq(own, none, plan).foreach(TestApis.undeploy)
  }

  test("of two plans, the one with the preset protects its calls, and the table protects the other's") {
    val (api, route)   = TestApis.deploy(
      s"table-plans-$suffix",
      backend.port,
      Seq(TestApis.plan("guarded", "apikey", Seq(preset)), TestApis.plan("bare", "apikey"))
    )
    val (guarded, gk)  = TestApis.subscribe(api, "guarded")
    val (bare, bk)     = TestApis.subscribe(api, "bare")
    try {
      table(api.id)
      // twice, and interleaved: what the table decided for one plan must not be kept for the other
      (1 to 2).foreach { _ =>
        assertEquals(reasons(decisions(route, TestApis.credentials(gk))), byThePlan)
        assertEquals(reasons(decisions(route, TestApis.credentials(bk))), byTheTable)
      }
    } finally {
      TestApis.unsubscribe(guarded, gk)
      TestApis.unsubscribe(bare, bk)
      TestApis.undeploy(api)
    }
  }

  test("a guard of the route or of its plan replaces the one of the table, which still lays down the others") {
    // the table refuses what these let through
    val guard             = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[CloudApimUploadGuard],
      config = NgPluginInstanceConfig(Json.obj("mode" -> "monitor"))
    )
    val (own, ownRoute)   = TestApis.deploy(s"table-guard-own-$suffix", backend.port, Seq(TestApis.plan("open", "keyless")), flow = Seq(guard))
    val (none, noneRoute) = TestApis.deploy(s"table-guard-none-$suffix", backend.port, Seq(TestApis.plan("open", "keyless")))
    val (plan, planRoute) = TestApis.deploy(s"table-guard-plan-$suffix", backend.port, Seq(TestApis.plan("open", "keyless", Seq(guard))))
    def upload(route: NgRoute): Int = {
      val file = "--it\r\nContent-Disposition: form-data; name=\"file\"; filename=\"shell.php\"\r\n\r\n<?php echo 1;\r\n--it--\r\n"
      Gateway.call(route, "/", "POST", Some(ByteString(file)), "multipart/form-data; boundary=it").status
    }
    try {
      tableOf(protection(None).copy(uploads = true), own.id, none.id, plan.id)
      assertEquals(upload(noneRoute), 415)
      assertEquals(upload(ownRoute), 200)
      assertEquals(upload(planRoute), 200)
      Seq(noneRoute, ownRoute, planRoute).foreach(route => assertEquals(reasons(decisions(route)), byTheTable, "the rest of the table runs"))
    } finally Seq(own, none, plan).foreach(TestApis.undeploy)
  }

  test("a guard that ran for the table and again for the consumer counts once, and the rest of the table stays") {
    val traffic = NgPluginInstance(NgPluginHelper.pluginId[CloudApimTrafficGuard])
    val config  = CloudApimSecuritySuiteGlobalPresetConfig(Seq(CloudApimSecuritySuiteGlobalRule(id = "all", preset = protection(None).copy(traffic = true))))
    val caller  = ClientIdentity(ip = "203.0.113.7")
    val attrs   = TypedMap.empty
    // the table reads the route and the caller, not the request
    def expand() = new CloudApimSecuritySuiteGlobalPreset()
      .expand(NgPresetPluginContext(null, config.json, attrs, NgRoute.fake.copy(id = s"route_table-key-$suffix")))
      .map(_.plugin)
    def surge() = ThreatBus.contribute(attrs, caller, ThreatSignal(source = "traffic", kind = "source_surge", weight = 40, tag = "traffic:source_surge"))

    assert(expand().contains(traffic.plugin), "the caller is not known yet")
    surge()
    surge()
    val key = ApiKey(clientId = "key", clientSecret = "key", clientName = "key", authorizedEntities = Seq.empty, plugins = Some(NgPluginsWithOverride(NgPlugins(Seq(traffic)), overrides = false)))
    attrs.put(otoroshi.plugins.Keys.ApiKeyKey -> key)
    val others = expand()
    assertEquals(others.contains(traffic.plugin), false)
    assert(others.contains(NgPluginHelper.pluginId[CloudApimWaf]))
    assertEquals(ThreatBus.current(attrs).map(_.signals.size), Some(1))
  }
}
