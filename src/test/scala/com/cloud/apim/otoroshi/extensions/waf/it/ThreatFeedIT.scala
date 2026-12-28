package com.cloud.apim.otoroshi.extensions.waf.it

import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{HttpEntity, HttpResponse, StatusCodes}
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import play.api.libs.json.{JsValue, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String

import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.Await
import scala.concurrent.duration.*

/** A threat feed through a real gateway: read, rolled back and moved by the module's own schedule and its routes. */
class ThreatFeedIT extends munit.FunSuite {

  override val munitTimeout = 5.minutes

  /** A list on a web server, with the `ETag` of what it holds and a `304` for who already has it. */
  private final class ListServer {
    @volatile var body = ""
    val calls          = new AtomicLong(0L)
    private val binding = Await.result(
      Http()(using Gateway.system)
        .newServerAt("127.0.0.1", 0)
        .bindSync { request =>
          calls.incrementAndGet()
          val etag = s""""${body.hashCode}""""
          if (request.headers.exists(h => h.is("if-none-match") && h.value == etag)) HttpResponse(StatusCodes.NotModified)
          else HttpResponse(headers = List(RawHeader("ETag", etag)), entity = HttpEntity(body))
        },
      10.seconds
    )
    def url: String  = s"http://127.0.0.1:${binding.localAddress.getPort}/list.txt"
    def stop(): Unit = { Await.result(binding.unbind(), 10.seconds); () }
  }

  private val feeds = "/apis/waf.extensions.cloud-apim.com/v1/threat-feeds"

  private def registry = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.reputation.states.registry

  private def waitUntil(what: String, timeout: FiniteDuration = 60.seconds)(cond: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!cond && System.currentTimeMillis() < deadline) Thread.sleep(250L)
    assert(cond, s"timed out waiting for $what")
  }

  private def ask(route: String, body: JsValue): JsValue =
    Gateway.post(s"/api/extensions/cloud-apim/extensions/waf/reputation/$route", body).json

  private def withFeed(url: String)(f: (String, JsValue) => Unit): Unit = {
    val id      = s"threat-feed_${java.util.UUID.randomUUID().toString.take(8)}"
    val feed    = Json.obj("id" -> id, "name" -> "threat-feed-it", "description" -> "", "enabled" -> true, "url" -> url, "action" -> "monitor")
    val created = Gateway.post(feeds, feed)
    assert(created.status < 300, s"could not create the feed: ${created.status} ${created.body}")
    try f(id, feed)
    finally { Gateway.delete(s"$feeds/$id"); () }
  }

  private def lists(id: String, ip: String): Boolean = registry.snapshot(id).exists(_.ranges.contains(ip))

  test("a rollback holds over the refreshes that follow, until the feed is refreshed by name") {
    val server = new ListServer()
    server.body = "10.0.0.0/24"
    try withFeed(server.url) { (id, _) =>
      waitUntil("the first list")(lists(id, "10.0.0.1"))
      server.body = "192.168.0.0/16"
      ask("_refresh", Json.obj("feed" -> id))
      assert(lists(id, "192.168.1.1"))

      assertEquals((ask("_rollback", Json.obj("feed" -> id)) \ "done").as[Boolean], true)
      // the restored content is as old as its last refresh, which makes the feed due: move it back in time for that
      registry.snapshot(id).foreach(s => registry.putSnapshot(s.copy(fetchedAt = 0L, notModified = true)))
      val asked = server.calls.get()
      waitUntil("the refresh that follows the rollback")(server.calls.get() > asked && registry.snapshot(id).exists(_.fetchedAt > 0L))
      assert(lists(id, "10.0.0.1"))
      assert(!lists(id, "192.168.1.1"))
      val status = (Gateway.await(Gateway.admin("/api/extensions/cloud-apim/extensions/waf/reputation/_status").get()).json \ "feeds").as[Seq[JsValue]]
        .find(f => (f \ "id").as[String] == id)
        .get
      assertEquals((status \ "snapshot" \ "rolled_back_from" \ "entries").asOpt[Int], Some(1))

      ask("_refresh", Json.obj())
      assert(lists(id, "10.0.0.1"), "refreshing every feed is not about this one")
      ask("_refresh", Json.obj("feed" -> id))
      assert(lists(id, "192.168.1.1"), "refreshing this one is")
      assertEquals((ask("_rollback", Json.obj("feed" -> id)) \ "done").as[Boolean], true, "and it can be rolled back again")
    } finally server.stop()
  }

  test("a url that cannot be asked is an error to show, and the one that corrects it is read at once") {
    val server = new ListServer()
    server.body = "10.0.0.0/24"
    try withFeed(server.url.stripPrefix("http://127.0.0.1")) { (id, feed) =>
      waitUntil("the error of the first url")(registry.snapshot(id).exists(_.error.isDefined))
      val updated = Gateway.await(Gateway.admin(s"$feeds/$id").put(Json.stringify(feed.as[play.api.libs.json.JsObject] ++ Json.obj("url" -> server.url))))
      assert(updated.status < 300, s"could not update the feed: ${updated.status} ${updated.body}")
      waitUntil("the list of the second url")(lists(id, "10.0.0.1"))
    } finally server.stop()
  }
}
