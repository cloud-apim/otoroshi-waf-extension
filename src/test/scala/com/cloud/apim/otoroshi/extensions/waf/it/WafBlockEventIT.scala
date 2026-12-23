package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.security.IdentityRef
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.{CloudApimSecuritySuitePreset, CloudApimWaf, IncomingRequestValidatorCloudApimWaf}
import play.api.libs.json.{JsValue, Json}

/** What the WAF refuses itself is in the security events, through a real gateway. */
class WafBlockEventIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private val policies  = "/apis/waf.extensions.cloud-apim.com/v1/threat-policies"
  private val injection = "/books?id=1%27%20OR%20%271%27%3D%271%27%20UNION%20SELECT%20password%20FROM%20users%20--"

  // an address of its own per test, so that its incident is only about the test
  private def browser(ip: String) =
    Seq("User-Agent" -> "Mozilla/5.0 (X11; Linux x86_64)", "Accept" -> "application/json", "X-Forwarded-For" -> ip)

  private def wafConfig(block: Boolean, rules: Seq[String]): String = Gateway.createWafConfig(
    Json.obj(
      "id"                  -> s"waf-config_${java.util.UUID.randomUUID().toString.take(8)}",
      "name"                -> "waf-block-event-it",
      "description"         -> "",
      "enabled"             -> true,
      "block"               -> block,
      "inspect_input_body"  -> false,
      "inspect_output_body" -> false,
      "rules"               -> rules
    )
  )

  // refuses at 90, which a block reaches alone since it is decisive
  private def threatPolicy(): String = {
    val id  = s"threat-policy_${java.util.UUID.randomUUID().toString.take(8)}"
    val res = Gateway.post(
      policies,
      Json.obj(
        "id"                 -> id,
        "name"               -> "waf-block-event-it",
        "description"        -> "",
        "enabled"            -> true,
        "dry_run"            -> false,
        "waf_block_decisive" -> true,
        "tiers"              -> Json.arr(Json.obj("min_score" -> 90, "action" -> "deny", "status" -> 403)),
        "exemptions"         -> Json.arr()
      )
    )
    if (res.status > 299) throw new RuntimeException(s"could not create the threat policy: ${res.status} ${res.body}")
    // the module reads policies from its own state, refreshed on the extension's sync tick
    Thread.sleep(2000L)
    id
  }

  private def signalTags(event: JsValue): Seq[String] = (event \ "threat" \ "signals").as[Seq[JsValue]].map(s => (s \ "tag").as[String])

  // the lines of the incident of the caller, as (category, enforced)
  private def incidentOf(ip: String, about: String = ""): Seq[(String, Boolean)] =
    Gateway.instance.env.adminExtensions
      .extension[CloudApimWafExtension]
      .get
      .security
      .incidents
      .byKey(IdentityRef("ip", ip).key)
      .toSeq
      .flatMap(_.timeline)
      .filter(_.message.contains(about))
      .map(e => (e.category, e.enforced))

  private def preset(waf: String, policy: String) = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[CloudApimSecuritySuitePreset],
    config = NgPluginInstanceConfig(
      Json.obj("gate" -> false, "bots" -> false, "reputation" -> false, "waf" -> true, "waf_config" -> waf, "threat_policy" -> policy)
    )
  )

  private def withRoute(name: String, block: Boolean, plugin: (String, String) => NgPluginInstance = preset)(f: NgRoute => Unit): Unit = {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val waf     = wafConfig(block, Seq("@import_preset crs", "SecRuleEngine On"))
    val policy  = threatPolicy()
    val route   = Gateway.createRoute(name, backend.port, Seq(plugin(waf, policy)))
    try f(route)
    finally {
      Gateway.deleteRoute(route)
      Gateway.deleteWafConfig(waf)
      Gateway.delete(s"$policies/$policy")
      backend.stop()
    }
  }

  test("a request the WAF refuses gives one security event, with the score of the policy, and one line in the incident") {
    withRoute("waf-block-event", block = true) { route =>
      val ip            = "198.51.100.61"
      val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, injection, headers = browser(ip)))
      assertEquals(res.status, 400)
      assertEquals(EmittedEvents.ofType(events, "CloudApimWafTrailEvent").size, 1)
      val security      = EmittedEvents.ofType(events, "CloudApimSecurityEvent")
      assertEquals(security.size, 1, security.toString)
      val event         = security.head
      assertEquals((event \ "event" \ "category").as[String], "waf")
      assertEquals((event \ "event" \ "action").as[String], "deny")
      assertEquals((event \ "event" \ "outcome").as[String], "blocked")
      assertEquals((event \ "threat" \ "score").as[Int], 100)
      assertEquals(signalTags(event), Seq("waf:blocked"))
      assert((event \ "message").as[String].contains("942100"), event.toString)
      assertEquals((event \ "source" \ "ip").as[String], ip)
      assertEquals(incidentOf(ip), Seq(("waf", true)))

      // a clean request is not refused
      val (clean, after) = EmittedEvents.of(route.id)(Gateway.call(route, "/books?page=1", headers = browser(ip)))
      assertEquals(clean.status, 200)
      assert(!EmittedEvents.ofType(after, "CloudApimSecurityEvent").exists(e => (e \ "event" \ "category").as[String] == "waf"))
    }
  }

  test("a WAF alone on its route, that does not contribute to the score, still says what it refused") {
    def alone(waf: String, policy: String) = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[CloudApimWaf],
      config = NgPluginInstanceConfig(Json.obj("ref" -> waf, "contribute" -> false))
    )
    withRoute("waf-block-event-alone", block = true, alone) { route =>
      val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, injection, headers = browser("198.51.100.62")))
      assertEquals(res.status, 400)
      val security      = EmittedEvents.ofType(events, "CloudApimSecurityEvent")
      assertEquals(security.size, 1, security.toString)
      assertEquals(signalTags(security.head), Seq("waf:blocked"))
    }
  }

  test("in monitoring, the decision stays the one of the threat response") {
    withRoute("waf-monitor-event", block = false) { route =>
      val ip            = "198.51.100.63"
      val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, injection, headers = browser(ip)))
      assertEquals(res.status, 403)
      val security      = EmittedEvents.ofType(events, "CloudApimSecurityEvent")
      assertEquals(security.map(e => ((e \ "event" \ "category").as[String], (e \ "event" \ "action").as[String])), Seq(("threat", "deny")))
      val incident      = incidentOf(ip)
      assert(incident.contains(("threat", true)) && !incident.contains(("waf", true)), incident.toString)
    }
  }

  test("the validator that runs before routing records its refusals too, without a route") {
    // it is in the global config, which other suites write as well, and some forget the incident read below
    Gateway.theCaller.acquire()
    Gateway.theTable.acquire()
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    // matches this test alone: every other suite goes through it meanwhile
    val waf     = wafConfig(
      block = true,
      Seq("SecRuleEngine On", """SecRule ARGS:waf_block_event_it "@streq 1" "id:9102,phase:1,deny,status:403,msg:'before routing'"""")
    )
    val route   = Gateway.createRoute("waf-block-event-early", backend.port, Seq.empty)
    val store   = Gateway.instance.env.datastores.globalConfigDataStore

    def config() = Gateway.await(store.singleton()(using Gateway.ec, Gateway.instance.env))
    val wasEnabled = config().plugins.enabled
    def validators(enabled: Boolean, slots: Seq[NgPluginInstance]): Unit = {
      val gc      = config()
      val plugins = gc.plugins.config.asObject ++ Json.obj("incoming_request_validators" -> slots.map(_.json))
      Gateway.await(store.set(gc.copy(plugins = gc.plugins.copy(enabled = enabled, config = plugins)), None)(using Gateway.ec, Gateway.instance.env))
      Thread.sleep(1500L)
    }

    try {
      validators(
        enabled = true,
        Seq(
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[IncomingRequestValidatorCloudApimWaf],
            config = NgPluginInstanceConfig(Json.obj("ref" -> waf))
          )
        )
      )
      val (res, events) = EmittedEvents.of("--")(Gateway.call(route, "/?waf_block_event_it=1"))
      assertEquals(res.status, 403)
      val refused       = EmittedEvents.ofType(events, "CloudApimSecurityEvent").filter(e => (e \ "message").as[String].contains("9102"))
      assertEquals(refused.size, 1, refused.toString)
      assertEquals((refused.head \ "event" \ "category").as[String], "waf")
      assertEquals((refused.head \ "event" \ "outcome").as[String], "blocked")
      // the relay reads the caller in this trail event too, and does not count the block again
      assertEquals(incidentOf("127.0.0.1", about = "9102"), Seq(("waf", true)))
      assertEquals(backend.calls.get(), 0L)
    } finally {
      validators(wasEnabled, Seq.empty)
      Gateway.theTable.release()
      Gateway.theCaller.release()
      Gateway.deleteRoute(route)
      Gateway.deleteWafConfig(waf)
      backend.stop()
    }
  }
}
