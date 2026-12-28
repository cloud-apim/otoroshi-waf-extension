package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.analytics.{PostureReport, RouteGovernance, RoutePosture}
import otoroshi.env.Env
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgPlugins, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.*
import play.api.libs.json.{JsObject, Json}

/**
 * OPS-1's posture view, through a real gateway.
 *
 * The finding this page exists for is the route with nothing on it, so most of these check that a
 * route is reported as *less* protected than someone might assume.
 */
class PostureIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  // a rule another suite writes in the table would claim the bare route this suite expects unprotected
  override def beforeAll(): Unit = Gateway.theTable.acquire()
  override def afterAll(): Unit  = Gateway.theTable.release()

  // the http route is a backoffice-session endpoint, so it is reached with the admin ui's cookie and
  // not an apikey. what is worth testing is the report, which the endpoint returns verbatim
  private def posture(): play.api.libs.json.JsValue =
    com.cloud.apim.otoroshi.extensions.waf.analytics.PostureReport.json(using Gateway.instance.env)

  private def routeEntry(id: String) =
    (posture() \ "routes").as[Seq[play.api.libs.json.JsObject]].find(o => (o \ "route_id").as[String] == s"route_$id")

  private def wafConfig(block: Boolean): String = Gateway.createWafConfig(
    Json.obj(
      "id"          -> s"waf-config_${java.util.UUID.randomUUID().toString.take(8)}",
      "name"        -> "posture-waf",
      "description" -> "",
      "enabled"     -> true,
      "block"       -> block,
      "rules"       -> Json.arr("SecRuleEngine On")
    )
  )

  test("a route with no security plugin at all is reported as unprotected") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val route   = Gateway.createRoute("posture-bare", backend.port, Seq.empty)
    try {
      val entry = routeEntry("posture-bare").get
      assertEquals((entry \ "covered").as[Boolean], false)
      assertEquals((entry \ "enforcing").as[Boolean], false)
      assertEquals((entry \ "waf").asOpt[String], None)
    } finally { Gateway.deleteRoute(route); backend.stop() }
  }

  test("a WAF in monitoring mode is covered but not enforcing") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val ref     = wafConfig(block = false)
    val route   = Gateway.createRoute(
      "posture-monitor",
      backend.port,
      Seq(NgPluginInstance(NgPluginHelper.pluginId[CloudApimWaf], config = NgPluginInstanceConfig(Json.obj("ref" -> ref))))
    )
    try {
      val entry = routeEntry("posture-monitor").get
      assertEquals((entry \ "covered").as[Boolean], true)
      assertEquals((entry \ "waf").as[String], "posture-waf")
      assertEquals((entry \ "waf_blocking").as[Boolean], false)
      assertEquals((entry \ "enforcing").as[Boolean], false, "monitoring is not enforcement")
    } finally { Gateway.deleteRoute(route); Gateway.deleteWafConfig(ref); backend.stop() }
  }

  test("a blocking WAF is enforcing") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val ref     = wafConfig(block = true)
    val route   = Gateway.createRoute(
      "posture-block",
      backend.port,
      Seq(NgPluginInstance(NgPluginHelper.pluginId[CloudApimWaf], config = NgPluginInstanceConfig(Json.obj("ref" -> ref))))
    )
    try {
      val entry = routeEntry("posture-block").get
      assertEquals((entry \ "waf_blocking").as[Boolean], true)
      assertEquals((entry \ "enforcing").as[Boolean], true)
    } finally { Gateway.deleteRoute(route); Gateway.deleteWafConfig(ref); backend.stop() }
  }

  test("the preset is read from its flags, without running the expansion") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val ref     = wafConfig(block = true)
    val route   = Gateway.createRoute(
      "posture-preset",
      backend.port,
      Seq(
        NgPluginInstance(
          NgPluginHelper.pluginId[CloudApimSecuritySuitePreset],
          config = NgPluginInstanceConfig(
            Json.obj("waf_config" -> ref, "bots" -> true, "reputation" -> true, "reputation_mode" -> "monitor")
          )
        )
      )
    )
    try {
      val entry = routeEntry("posture-preset").get
      assertEquals((entry \ "via_preset").as[Boolean], true)
      assertEquals((entry \ "waf").as[String], "posture-waf")
      assertEquals((entry \ "bots").as[Boolean], true)
      assertEquals((entry \ "reputation").as[String], "monitor")
      assertEquals((entry \ "gate").as[Boolean], true, "the gate defaults on in the preset")
      assertEquals((entry \ "fail2ban").asOpt[String], None, "fail2ban defaults off, so it must not be claimed")
    } finally { Gateway.deleteRoute(route); Gateway.deleteWafConfig(ref); backend.stop() }
  }

  test("a fabric with no policy counts as dry run, because the built-in one is") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val route   = Gateway.createRoute(
      "posture-fabric",
      backend.port,
      Seq(NgPluginInstance(NgPluginHelper.pluginId[CloudApimThreatResponse], config = NgPluginInstanceConfig(Json.obj())))
    )
    try {
      val entry = routeEntry("posture-fabric").get
      assertEquals((entry \ "response").as[Boolean], true)
      assertEquals((entry \ "policy_dry_run").as[Boolean], true)
      assertEquals((entry \ "enforcing").as[Boolean], false)
    } finally { Gateway.deleteRoute(route); backend.stop() }
  }

  // the guards are read off a route that is not in the router: nothing here needs a call
  private def of(slots: Seq[NgPluginInstance], preset: Option[JsObject] = None): RoutePosture = {
    given env: Env = Gateway.instance.env
    PostureReport.of(NgRoute.fake.copy(plugins = NgPlugins(slots)), RouteGovernance(workspaceId = preset.map(_ => "rule"), preset = preset))
  }

  private def slot(plugin: String, config: JsObject) = NgPluginInstance(plugin, config = NgPluginInstanceConfig(config))

  private def contract(spec: String): String = {
    val id  = s"api-contract_${java.util.UUID.randomUUID().toString.take(8)}"
    val res = Gateway.post("/apis/waf.extensions.cloud-apim.com/v1/api-contracts", Json.obj("id" -> id, "name" -> "posture", "spec" -> spec))
    assert(res.status < 300, res.body)
    Gateway.await(Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.security.syncStates())
    id
  }

  private def deleteContract(id: String): Unit = { Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/api-contracts/$id"); () }

  private val spec =
    """openapi: 3.0.3
      |info: { title: posture, version: "1" }
      |paths:
      |  /: { get: { responses: { "200": { description: ok } } } }
      |""".stripMargin

  test("a route with any plugin of the suite is covered, whether it comes from a slot, a preset or the table") {
    val ref      = wafConfig(block = false)
    val api      = contract(spec)
    val settings = Json.obj("waf_config" -> ref, "api_contract_id" -> api)
    val preset   = new CloudApimSecuritySuitePreset()
    try {
      Thread.sleep(1500L)
      // read off the preset, so that a plugin added to the suite is checked here without being named
      PresetSuite.switches.foreach { switch =>
        val config = PresetSuite.only(Seq(switch), settings)
        preset.instances(config).foreach { guard =>
          val json = config.json.as[JsObject]
          assert(of(Seq(guard)).covered, s"a slot of ${guard.plugin} is not seen")
          assert(of(Seq(slot(NgPluginHelper.pluginId[CloudApimSecuritySuitePreset], json))).covered, s"$switch is not seen in a preset")
          assert(of(Seq.empty, Some(json)).covered, s"$switch is not seen in the table")
        }
      }
      assertEquals(of(Seq.empty, Some(PresetSuite.only(Seq.empty, settings).json.as[JsObject])).covered, false, "a preset with nothing on")
    } finally { Gateway.deleteWafConfig(ref); deleteContract(api) }
  }

  test("each guard says whether it acts, scores or only watches, and counts as enforcing when it acts") {
    val api     = contract(spec)
    val broken  = contract("not a contract")
    val logOnly = JsObject(com.cloud.apim.otoroshi.extensions.waf.dlp.Detectors.all.map(d => d.id -> Json.toJson("log")))
    val off     = JsObject(com.cloud.apim.otoroshi.extensions.waf.dlp.Detectors.all.map(d => d.id -> Json.toJson("off")))
    try {
      def check(plugin: String, field: String, config: JsObject, mode: Option[String], acts: Boolean): Unit = {
        val posture = of(Seq(slot(plugin, config)))
        assertEquals((posture.json \ field).asOpt[String], mode, s"$field with $config")
        assertEquals(posture.covered, mode.isDefined, s"$field with $config")
        assertEquals(posture.enforcing, acts, s"$field with $config")
      }
      val uploads = NgPluginHelper.pluginId[CloudApimUploadGuard]
      check(uploads, "uploads", Json.obj(), Some("enforce"), acts = true)
      check(uploads, "uploads", Json.obj("mode" -> "monitor"), Some("monitor"), acts = false)
      check(NgPluginHelper.pluginId[CloudApimLoginGuard], "login", Json.obj(), Some("score"), acts = false)
      check(NgPluginHelper.pluginId[CloudApimTrafficGuard], "traffic", Json.obj(), Some("score"), acts = false)
      val patterns = NgPluginHelper.pluginId[CloudApimPatternGuard]
      check(patterns, "patterns", Json.obj(), Some("review"), acts = false)
      check(patterns, "patterns", Json.obj("mode" -> "observe"), Some("observe"), acts = false)
      val objects = NgPluginHelper.pluginId[CloudApimObjectGuard]
      check(objects, "objects", Json.obj(), Some("alert"), acts = false)
      check(objects, "objects", Json.obj("contribute" -> true), Some("score"), acts = false)
      check(objects, "objects", Json.obj("budget" -> 10), Some("block"), acts = true)
      check(objects, "objects", Json.obj("budget" -> 10, "budget_action" -> "log"), Some("alert"), acts = false)
      check(objects, "objects", Json.obj("paths" -> Json.arr(Json.obj("path" -> "/orders/{id}", "budget" -> 5))), Some("block"), acts = true)
      val contracts = NgPluginHelper.pluginId[CloudApimApiContract]
      check(contracts, "api_contract", Json.obj("contract" -> api), Some("monitor"), acts = false)
      check(contracts, "api_contract", Json.obj("contract" -> api, "mode" -> "enforce"), Some("enforce"), acts = true)
      check(contracts, "api_contract", Json.obj("contract" -> "api-contract_none", "mode" -> "enforce"), None, acts = false)
      check(contracts, "api_contract", Json.obj("contract" -> broken, "mode" -> "enforce"), None, acts = false)
      val leakage = NgPluginHelper.pluginId[CloudApimErrorLeakageGuard]
      check(leakage, "error_leakage", Json.obj(), Some("mask"), acts = true)
      check(leakage, "error_leakage", Json.obj("mode" -> "monitor"), Some("monitor"), acts = false)
      val sensitive = NgPluginHelper.pluginId[CloudApimSensitiveDataGuard]
      check(sensitive, "sensitive_data", Json.obj(), Some("enforce"), acts = true)
      check(sensitive, "sensitive_data", Json.obj("mode" -> "monitor"), Some("monitor"), acts = false)
      check(sensitive, "sensitive_data", Json.obj("detectors" -> logOnly), Some("monitor"), acts = false)
      check(sensitive, "sensitive_data", Json.obj("detectors" -> off), None, acts = false)
    } finally { deleteContract(api); deleteContract(broken) }
  }

  test("a guard of the table is read with the settings of its rule, and one of the route comes first") {
    val rule = PresetSuite.only(Seq("uploads", "objects"), Json.obj("uploads_mode" -> "enforce", "objects_budget" -> 100)).json.as[JsObject]
    def modes(p: RoutePosture) = Seq("uploads", "objects").map(guard => (p.json \ guard).asOpt[String])
    val table                  = of(Seq.empty, Some(rule))
    assertEquals(modes(table), Seq(Some("enforce"), Some("block")))
    assertEquals(table.enforcing, true)
    // the table leaves the guard of the route alone
    val own                    = of(Seq(slot(NgPluginHelper.pluginId[CloudApimUploadGuard], Json.obj("mode" -> "monitor"))), Some(rule))
    assertEquals(modes(own), Seq(Some("monitor"), Some("block")))
    assertEquals(own.source, "workspace")
  }

  test("the summary counts what the page leads with") {
    val summary = (posture() \ "summary").as[play.api.libs.json.JsObject]
    val total     = (summary \ "total").as[Int]
    assertEquals((summary \ "covered").as[Int] + (summary \ "uncovered").as[Int], total)
    assert((summary \ "enforcing").as[Int] <= (summary \ "covered").as[Int])
  }
}
