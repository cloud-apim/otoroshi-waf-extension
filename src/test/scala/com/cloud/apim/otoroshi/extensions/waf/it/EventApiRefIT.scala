package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.security.IdentityRef
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimSecuritySuitePreset
import play.api.libs.json.{JsNull, JsObject, JsValue, Json}

import scala.concurrent.duration.*

/** A security event on the route of an `Api` says which plan and which subscription the call was on. */
class EventApiRefIT extends munit.FunSuite {

  override val munitTimeout = 5.minutes

  // bans the test client itself: no other suite doing so may run meanwhile
  override def beforeAll(): Unit = Gateway.theCaller.acquire()
  override def afterAll(): Unit  = Gateway.theCaller.release()

  private def mod     = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.security
  private val caller  = IdentityRef("ip", "127.0.0.1")

  // no policy: the built-in one records and enforces nothing
  private def preset(config: JsObject) = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[CloudApimSecuritySuitePreset],
    config = NgPluginInstanceConfig(Json.obj("bots" -> false, "reputation" -> false) ++ config)
  )

  private def withWaf(f: NgPluginInstance => Unit): Unit = {
    val waf = Gateway.createWafConfig(
      Json.obj(
        "id"                  -> s"waf-config_${java.util.UUID.randomUUID().toString.take(8)}",
        "name"                -> "event-api-ref-it",
        "description"         -> "",
        "enabled"             -> true,
        "block"               -> false,
        "inspect_input_body"  -> false,
        "inspect_output_body" -> false,
        "rules"               -> Seq("SecRuleEngine On", """SecRule ARGS:probe "@streq 1" "id:1000,phase:1,deny,status:403,msg:'probe'"""")
      )
    )
    try f(preset(Json.obj("gate" -> false, "waf" -> true, "waf_config" -> waf)))
    finally Gateway.deleteWafConfig(waf)
  }

  private def eventOf(route: NgRoute, headers: Seq[(String, String)] = Seq.empty): JsValue = {
    val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, "/?probe=1", headers = headers))
    assertEquals(res.status, 200)
    val security      = EmittedEvents.ofType(events, "CloudApimSecurityEvent")
    assertEquals(security.size, 1, security.toString)
    (security.head \ "otoroshi").as[JsValue]
  }

  test("the key of a subscription gives the api, the plan and the subscription, a keyless plan has no subscription") {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    withWaf { waf =>
      val (keyed, keyedRoute)   = TestApis.deploy("api-ref-keyed", backend.port, Seq(TestApis.plan("gold", "apikey")), flow = Seq(waf))
      val (public, publicRoute) = TestApis.deploy("api-ref-keyless", backend.port, Seq(TestApis.plan("open", "keyless")), flow = Seq(waf))
      val (sub, key)            = TestApis.subscribe(keyed, "gold")
      try {
        val withKey = eventOf(keyedRoute, TestApis.credentials(key))
        assertEquals((withKey \ "api_id").as[String], keyed.id)
        assertEquals((withKey \ "api_ref").as[JsValue], Json.obj("api" -> keyed.id, "plan" -> "gold", "sub" -> sub))

        // the waf trail of the same call is about the same api and key
        val (_, events) = EmittedEvents.of(keyedRoute.id)(Gateway.call(keyedRoute, "/?probe=1", headers = TestApis.credentials(key)))
        val trail       = EmittedEvents.ofType(events, "CloudApimWafTrailEvent").head
        assertEquals((trail \ "apikey").as[String], key.clientId)
        assertEquals((trail \ "route" \ "api_ref").as[String], keyed.id)

        val open = eventOf(publicRoute)
        assertEquals((open \ "api_ref").as[JsValue], Json.obj("api" -> public.id, "plan" -> "open", "sub" -> JsNull))
      } finally {
        TestApis.unsubscribe(sub, key)
        TestApis.undeploy(keyed)
        TestApis.undeploy(public)
        backend.stop()
      }
    }
  }

  test("a call judged before any plan identified it only has its api, and a plain route has none") {
    val backend     = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    // the gate runs before the plans look for a consumer
    val gate        = preset(Json.obj("waf" -> false, "response" -> false))
    val (api, open) = TestApis.deploy("api-ref-gate", backend.port, Seq(TestApis.plan("open", "keyless")), flow = Seq(gate))
    val plain       = Gateway.createRoute("api-ref-plain", backend.port, Seq(gate))
    try {
      Gateway.await(mod.allowlist.remove(caller))
      assert(Gateway.await(mod.bans.ban(caller, 1.hour, "api ref integration test")).issued)
      assertEquals((eventOf(open) \ "api_ref").as[JsValue], Json.obj("api" -> api.id, "plan" -> JsNull, "sub" -> JsNull))
      assertEquals((eventOf(plain) \ "api_ref").as[JsValue], JsNull)
    } finally {
      Gateway.await(mod.bans.unban(caller))
      TestApis.undeploy(api)
      Gateway.deleteRoute(plain)
      backend.stop()
    }
  }
}
