package com.cloud.apim.otoroshi.extensions.waf.it

import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{HttpResponse, StatusCode, StatusCodes}
import org.apache.pekko.util.ByteString
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimUploadGuard
import play.api.libs.json.{JsObject, JsValue, Json}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * OPS-6 through a real gateway: an alert rule saved through the admin api, an attack on a route,
 * and the one message a webhook receives for it.
 */
class AlertIT extends munit.FunSuite {

  override val munitTimeout = 5.minutes

  private def ext = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get

  /** A webhook, that quotes in its answer the path and the token it was called with, as a careless one does. */
  private final class Hook(status: StatusCode = StatusCodes.OK) {
    val received = new ConcurrentLinkedQueue[JsValue]()
    val quoted   = new ConcurrentLinkedQueue[String]()
    private val binding = Await.result(
      Http()(using Gateway.system)
        .newServerAt("127.0.0.1", 0)
        .bind { request =>
          request.entity
            .toStrict(5.seconds)(using Gateway.mat)
            .map { entity =>
              val quote = s"${request.uri.path} ${request.headers.find(_.is("x-token")).map(_.value).getOrElse("-")}"
              received.add(Json.parse(entity.data.utf8String))
              quoted.add(quote)
              HttpResponse(status, entity = quote)
            }(using Gateway.ec)
        },
      10.seconds
    )
    def url: String  = s"http://127.0.0.1:${binding.localAddress.getPort}/hook"
    def stop(): Unit = { Await.result(binding.unbind(), 10.seconds); () }
  }

  private def waitUntil(what: String, timeout: FiniteDuration = 30.seconds)(cond: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!cond && System.currentTimeMillis() < deadline) Thread.sleep(200)
    assert(cond, s"timed out waiting for $what")
  }

  test("an attack on a route is one webhook message, carrying the incident") {
    val hook    = new Hook()
    val ruleId  = s"alert-rule_it_${System.nanoTime()}"
    val created = Gateway.post(
      "/apis/waf.extensions.cloud-apim.com/v1/alert-rules",
      Json.obj(
        "id"               -> ruleId,
        "name"             -> "Uploads refused",
        "trigger"          -> "incident",
        "min_score"        -> 50,
        "categories"       -> Json.arr("upload"),
        "cooldown_seconds" -> 600,
        "channel"          -> Json.obj("kind" -> "webhook", "url" -> hook.url, "headers" -> Json.obj("X-Token" -> "secret"))
      )
    )
    assert(created.status < 300, created.body)
    Await.result(ext.security.syncStates(), 30.seconds)
    waitUntil("the rule to reach the state")(ext.security.states.alertRule(ruleId).isDefined)

    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val route   = Gateway.createRoute(
      "ops6-upload",
      backend.port,
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[CloudApimUploadGuard], config = NgPluginInstanceConfig(Json.obj())))
    )
    try {
      val body = ByteString(
        "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"shell.php\"\r\n\r\n<?php echo 1;\r\n--b--\r\n"
      )
      (1 to 5).foreach { _ =>
        assertEquals(Gateway.call(route, "/upload", "POST", Some(body), "multipart/form-data; boundary=b").status, 415)
      }
      waitUntil("the webhook to receive the alert")(!hook.received.isEmpty)
      Thread.sleep(1500)
      val alerts = hook.received.asScala.toSeq
      assertEquals(alerts.size, 1, s"five refusals of one attacker: $alerts")
      val alert  = alerts.head
      assertEquals((alert \ "trigger").as[String], "incident")
      assertEquals((alert \ "rule" \ "id").as[String], ruleId)
      assertEquals((alert \ "identity" \ "kind").as[String], "ip")
      assert((alert \ "details" \ "categories").as[Seq[String]].contains("upload"), alert.toString)
    } finally {
      Gateway.deleteRoute(route)
      backend.stop()
      hook.stop()
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/alert-rules/$ruleId")
    }
  }

  // ---------------------------------------------------------------- the test of a rule being edited

  // a vault every install has, and a secret every machine has: the environment, and the home directory
  private val reference = "${vault://env/HOME}"
  private val secret    = sys.env("HOME")

  private def withRule[A](channel: JsObject)(f: JsObject => A): A = {
    val path = "/apis/waf.extensions.cloud-apim.com/v1/alert-rules"
    val id   = s"alert-rule_test_${System.nanoTime()}"
    // on a route nobody has: the attacks of the suites that run at the same time are not for this rule
    val rule = Json.obj("id" -> id, "name" -> "from the vault", "routes" -> Json.arr(s"$id-route"), "channel" -> channel)
    val res  = Gateway.post(path, rule)
    assert(res.status < 300, res.body)
    // what the form holds: the rule as the admin api gives it
    try f(Gateway.await(Gateway.admin(s"$path/$id").get()).json.as[JsObject])
    finally { Gateway.delete(s"$path/$id"); () }
  }

  private def tested(rule: JsObject): JsValue = askTest(Json.obj("rule" -> rule))

  private def askTest(what: JsObject): JsValue = {
    val res = StudioApiClient.send(StudioApiClient.superKey, "POST", "/api/extensions/cloud-apim/extensions/waf/security/_alert_test", what)
    assertEquals(res.status, 200, res.body)
    assert(!res.body.contains(secret), s"the secret came back: ${res.body}")
    res.json
  }

  test("the test of a saved rule reads its vault references, and shows none of what they hold") {
    val hook = new Hook(StatusCodes.Unauthorized)
    try {
      val channel = Json.obj("kind" -> "webhook", "url" -> s"${hook.url}$reference", "headers" -> Json.obj("X-Token" -> s"Bearer $reference"))
      withRule(channel) { rule =>
        assertEquals((rule \ "channel" \ "url").as[String], s"${hook.url}$reference", "the form holds the reference")
        val res = tested(rule ++ Json.obj("name" -> "renamed in the form"))
        assertEquals(hook.quoted.asScala.toSeq, Seq(s"/hook$secret Bearer $secret"))
        assert((hook.received.peek() \ "title").as[String].contains("renamed in the form"), hook.received.peek().toString)
        assertEquals((res \ "delivery" \ "status").as[Int], 401)
        assertEquals((res \ "done").as[Boolean], false)
      }
    } finally hook.stop()
  }

  test("a channel that cannot be reached, or an url that is not one, does not show the secret either") {
    val gone = new Hook()
    gone.stop()
    withRule(Json.obj("kind" -> "webhook", "url" -> s"${gone.url}$reference"))(rule => assertEquals((tested(rule) \ "delivery" \ "status").as[Int], 0))
    withRule(Json.obj("kind" -> "webhook", "url" -> reference))(rule => assertEquals((tested(rule) \ "delivery" \ "status").as[Int], 0))
  }

  test("a saved rule is tested by its id too") {
    val hook = new Hook()
    try withRule(Json.obj("kind" -> "webhook", "url" -> hook.url)) { rule =>
      Await.result(ext.security.syncStates(), 30.seconds)
      assertEquals((askTest(Json.obj("id" -> (rule \ "id").as[String])) \ "done").as[Boolean], true)
      assertEquals(hook.received.size, 1)
      assertEquals((askTest(Json.obj("id" -> "alert-rule_never_saved")) \ "error").as[String], "no rule to test")
    } finally hook.stop()
  }

  test("a vault reference that is not saved as it is tested is not read") {
    val saved = new Hook()
    val other = new Hook()
    try {
      def refused(rule: JsObject): Unit = {
        val res = tested(rule)
        assertEquals((res \ "done").as[Boolean], false)
        assert((res \ "error").as[String].contains("save"), res.toString)
      }
      val channel = Json.obj("kind" -> "webhook", "url" -> saved.url, "headers" -> Json.obj("X-Token" -> reference))
      withRule(channel) { rule =>
        refused(rule ++ Json.obj("channel" -> (channel ++ Json.obj("url" -> other.url))))
        refused(rule ++ Json.obj("channel" -> (channel ++ Json.obj("headers" -> Json.obj("X-Token" -> "${vault://env/PATH}")))))
        refused(rule ++ Json.obj("id" -> "alert-rule_never_saved"))
      }
      withRule(Json.obj("kind" -> "webhook", "url" -> saved.url)) { rule =>
        refused(rule ++ Json.obj("channel" -> channel))
        // the rest of the rule goes to the channel too: a reference there is text
        val res = tested(rule ++ Json.obj("name" -> reference, "channel" -> Json.obj("kind" -> "webhook", "url" -> other.url)))
        assertEquals((res \ "done").as[Boolean], true)
        assertEquals((res \ "delivery" \ "body").as[String], "/hook -", "what a channel says is shown when it was sent no secret")
        assert((other.received.peek() \ "title").as[String].contains(reference), other.received.peek().toString)
      }
      assertEquals((saved.received.size, other.received.size), (0, 1))
    } finally { saved.stop(); other.stop() }
  }
}
