package com.cloud.apim.otoroshi.extensions.waf.it

import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimBotGuard
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}

/** What the bot guard refuses is in the security events, through a real gateway. */
class BotDenialIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private val policies = "/apis/waf.extensions.cloud-apim.com/v1/bot-policies"

  private def withPolicy(id: String, policy: JsObject)(f: NgRoute => Unit): Unit = {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val res     = Gateway.post(policies, Json.obj("id" -> id, "name" -> id, "description" -> "", "enabled" -> true) ++ policy)
    if (res.status > 299) throw new RuntimeException(s"could not create the bot policy: ${res.status} ${res.body}")
    // the module reads policies from its own state, refreshed on the extension's sync tick
    Thread.sleep(2000L)
    val route   = Gateway.createRoute(
      id,
      backend.port,
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[CloudApimBotGuard], config = NgPluginInstanceConfig(Json.obj("policy" -> id))))
    )
    try f(route)
    finally {
      Gateway.deleteRoute(route)
      Gateway.delete(s"$policies/$id")
      backend.stop()
    }
  }

  private def call(route: NgRoute, userAgent: String): (Int, Seq[JsValue]) = {
    val (res, events) = EmittedEvents.of(route.id)(Gateway.call(route, "/", headers = Seq("User-Agent" -> userAgent)))
    (res.status, EmittedEvents.ofType(events, "CloudApimSecurityEvent"))
  }

  private def assertDenial(event: JsValue, route: NgRoute, tag: String): Unit = {
    assertEquals((event \ "event" \ "category").as[String], "bot")
    assertEquals((event \ "event" \ "action").as[String], "deny")
    assertEquals((event \ "event" \ "outcome").as[String], "blocked")
    assertEquals((event \ "threat" \ "tags").as[Seq[String]], Seq(tag))
    assertEquals((event \ "threat" \ "signals").as[JsArray].value.map(s => (s \ "tag").as[String]).toSeq, Seq(tag))
    assertEquals((event \ "otoroshi" \ "route_id").as[String], route.id)
    assertEquals((event \ "source" \ "ip").as[String], "127.0.0.1")
  }

  test("a crawler the policy denies is recorded, one it only watches is not") {
    val rules = Json.arr(
      Json.obj("target" -> "name:gptbot", "action" -> "deny", "weight" -> 0),
      Json.obj("target" -> "*", "action" -> "monitor", "weight" -> 5)
    )
    withPolicy("bot-denial-rule", Json.obj("rules" -> rules, "deny_status" -> 403)) { route =>
      val (status, events) = call(route, "Mozilla/5.0 (compatible; GPTBot/1.2; +https://openai.com/gptbot)")
      assertEquals(status, 403)
      assertEquals(events.size, 1)
      assertDenial(events.head, route, "bot:ai:gptbot")
      assert((events.head \ "message").as[String].contains("gptbot"), events.head.toString)

      val (watched, none) = call(route, "Mozilla/5.0 (compatible; CCBot/2.0; +https://commoncrawl.org/faq/)")
      assertEquals(watched, 200)
      assertEquals(none, Seq.empty[JsValue])
    }
  }

  test("an impersonator is recorded when the policy denies it") {
    val policy = Json.obj("verify_known_bots" -> true, "impersonator_action" -> "deny", "impersonator_weight" -> 60)
    withPolicy("bot-denial-impersonator", policy) { route =>
      val googlebot = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"
      // the first call only starts the reverse dns check, which 127.0.0.1 cannot pass
      Gateway.call(route, "/", headers = Seq("User-Agent" -> googlebot))
      Thread.sleep(1500L)
      val (status, events) = call(route, googlebot)
      assertEquals(status, 403)
      assertEquals(events.size, 1)
      assertDenial(events.head, route, "bot:impersonator:googlebot")
      assertEquals((events.head \ "threat" \ "score").as[Int], 60)
    }
  }
}
