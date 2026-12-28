package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.challenge.{Interstitial, Pow}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.stream.Materializer
import org.apache.pekko.util.ByteString
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimThreatResponse
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse

import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext}

/** A challenge through a real gateway: the page, the answer posted back to it, and the clearance it earns. */
class ChallengeIT extends munit.FunSuite {

  override val munitTimeout = 5.minutes

  private val entities = "/apis/waf.extensions.cloud-apim.com/v1"

  /** A siteverify endpoint: it says yes to `good`, sent with the secret under the one name it knows. */
  private class SiteVerify(param: String)(using ActorSystem, Materializer, ExecutionContext) {
    val sent: AtomicReference[Map[String, String]] = new AtomicReference(Map.empty)
    private val binding                            = Await.result(
      Http().newServerAt("127.0.0.1", 0).bind { request =>
        request.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map { body =>
          val form = body.utf8String.split("&").toSeq.map(_.split("=", 2)).collect { case Array(k, v) => (k, URLDecoder.decode(v, "UTF-8")) }.toMap
          sent.set(form)
          val ok   = form.get("secret").contains("it-secret") && form.get(param).contains("good")
          HttpResponse(entity = HttpEntity(ContentTypes.`application/json`, Json.stringify(Json.obj("success" -> ok))))
        }
      },
      30.seconds
    )
    def url: String                                = s"http://127.0.0.1:${binding.localAddress.getPort}/siteverify"
    def stop(): Unit                               = { Await.result(binding.unbind(), 10.seconds); () }
  }

  private def create(plural: String, body: JsValue): Unit = {
    val res = Gateway.post(s"$entities/$plural", body)
    if (res.status > 299) throw new RuntimeException(s"could not create the entity: ${res.status} ${res.body}")
  }

  /** A route that challenges every caller with the given provider. */
  private def withChallenge(id: String, provider: JsObject)(f: NgRoute => Unit): Unit = {
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    create("challenge-providers", Json.obj("id" -> s"challenge-provider_$id", "name" -> id, "enabled" -> true) ++ provider)
    create(
      "threat-policies",
      Json.obj(
        "id"                 -> s"threat-policy_$id",
        "name"               -> id,
        "enabled"            -> true,
        "dry_run"            -> false,
        "challenge_provider" -> s"challenge-provider_$id",
        "tiers"              -> Json.arr(Json.obj("min_score" -> 0, "action" -> "challenge"))
      )
    )
    // the module reads both from its own state, refreshed on the extension's sync tick
    Thread.sleep(2000L)
    val route   = Gateway.createRoute(
      id,
      backend.port,
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[CloudApimThreatResponse], config = NgPluginInstanceConfig(Json.obj("policy" -> s"threat-policy_$id"))))
    )
    try f(route)
    finally {
      Gateway.deleteRoute(route)
      Gateway.delete(s"$entities/threat-policies/threat-policy_$id")
      Gateway.delete(s"$entities/challenge-providers/challenge-provider_$id")
      backend.stop()
    }
  }

  private def answer(route: NgRoute, submission: JsValue): WSResponse =
    Gateway.call(route, "/", "POST", headers = Seq(Interstitial.submissionHeader -> Json.stringify(submission)))

  private def assertCleared(route: NgRoute, answered: WSResponse): Unit = {
    assertEquals(answered.status, 204, answered.body)
    val cookie = answered.cookie("cloud-apim-clearance").get
    val after  = Gateway.call(route, "/", headers = Seq("Cookie" -> s"${cookie.name}=${cookie.value}"))
    assertEquals(after.body, """{"ok":true}""")
  }

  test("the page asks for a puzzle, and its solution lets the caller through") {
    withChallenge("challenge-pow", Json.obj("type" -> "pow", "difficulty_floor" -> 8, "difficulty_ceiling" -> 8)) { route =>
      val page    = Gateway.call(route)
      assert(page.contentType.startsWith("text/html"), page.contentType)
      val payload = Json.parse("""var payload = (\{.*\});""".r.findFirstMatchIn(page.body).get.group(1))
      val puzzle  = (payload \ "challenge").as[String]
      val nonce   = LazyList.from(0).map(_.toString).find(n => Pow.solves(puzzle, n, (payload \ "difficulty").as[Int])).get
      assertCleared(route, answer(route, Json.obj("challenge" -> puzzle, "nonce" -> nonce)))
    }
  }

  // as they were stored before the name of the parameter was a field of theirs
  Seq(
    ("friendly-captcha", "frc-captcha-solution", "solution"),
    ("turnstile", "cf-turnstile-response", "response")
  ).foreach { case (preset, field, param) =>
    test(s"the answer of a $preset widget is verified as '$param'") {
      val verify = new SiteVerify(param)(using Gateway.system, Gateway.mat, Gateway.ec)
      try {
        val provider = Json.obj(
          "type"              -> "vendor",
          "preset_ref"        -> preset,
          "widget_script_url" -> "https://vendor.example/widget.js",
          "response_field"    -> field,
          "verify_url"        -> verify.url,
          "site_key"          -> "it-site",
          "secret_key"        -> "it-secret"
        )
        withChallenge(s"challenge-$preset", provider) { route =>
          assert(Gateway.call(route).body.contains(field))
          assertEquals(answer(route, Json.obj("token" -> "bad")).status, 403)
          val good = answer(route, Json.obj("token" -> "good"))
          assertEquals(verify.sent.get() - "remoteip", Map("secret" -> "it-secret", param -> "good"))
          assertCleared(route, good)
        }
      } finally verify.stop()
    }
  }
}
