package com.cloud.apim.otoroshi.extensions.waf.it

import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimSecuritySuitePreset
import play.api.libs.json.{JsValue, Json}

/** What the core rule set brings to the threat score, through a real gateway. */
class WafSignalIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private val browser = Seq("User-Agent" -> "Mozilla/5.0 (X11; Linux x86_64)", "Accept" -> "application/json")

  test("a clean request scores nothing under the core rule set, and an injection names what detected it") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val config  = Gateway.createWafConfig(
      Json.obj(
        "id"                  -> s"waf-config_${java.util.UUID.randomUUID().toString.take(8)}",
        "name"                -> "waf-signal-it",
        "description"         -> "",
        "enabled"             -> true,
        "block"               -> false,
        "inspect_input_body"  -> false,
        "inspect_output_body" -> false,
        "rules"               -> Seq("@import_preset crs", "SecRuleEngine On")
      )
    )
    // no policy: the built-in one records and enforces nothing. no gate: other suites ban this caller
    val route   = Gateway.createRoute(
      "waf-signal",
      backend.port,
      Seq(
        NgPluginInstance(
          plugin = NgPluginHelper.pluginId[CloudApimSecuritySuitePreset],
          config = NgPluginInstanceConfig(Json.obj("gate" -> false, "bots" -> false, "reputation" -> false, "waf" -> true, "waf_config" -> config))
        )
      )
    )
    try {
      def decisions(path: String): Seq[JsValue] = {
        val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, path, headers = browser))
        assertEquals(res.status, 200)
        assert(EmittedEvents.ofType(events, "CloudApimWafTrailEvent").nonEmpty, "the WAF is expected to have run")
        EmittedEvents.ofType(events, "CloudApimSecurityEvent")
      }

      assertEquals(decisions("/books?page=1"), Seq.empty[JsValue])

      val injection = decisions("/books?id=1%27%20OR%20%271%27%3D%271%27%20UNION%20SELECT%20password%20FROM%20users%20--")
      assertEquals(injection.size, 1)
      val signals   = (injection.head \ "threat" \ "signals").as[Seq[JsValue]]
      assertEquals(signals.map(s => (s \ "tag").as[String]), Seq("waf:blocked"))
      val detail    = (signals.head \ "detail").as[String]
      assert(detail.contains("942100"), detail)
      assert(!detail.contains("900990") && !detail.contains("90110"), detail)
    } finally {
      Gateway.deleteRoute(route)
      Gateway.deleteWafConfig(config)
      backend.stop()
    }
  }
}
