package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.entities.WafRuleset
import com.cloud.apim.otoroshi.extensions.waf.feeds.TestSigner
import org.apache.pekko.util.ByteString
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimWaf
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String

import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}

/**
 * WAF-2 and WAF-3 through a real gateway: a signed bundle served over HTTP, checked and installed
 * as a managed ruleset a WAF config blocks with, a newer version replacing it, a rollback putting
 * the old one back and holding there, and what is refused is never installed.
 */
class RuleFeedIT extends munit.FunSuite {

  import TestSigner.*

  override val munitTimeout = 5.minutes

  private def ext                     = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get
  private def await[A](f: Future[A]): A = Await.result(f, 60.seconds)

  private val signer = keys()

  private def serve(body: String) =
    new TestBackend(contentType = "application/json", responseBody = ByteString(body))(using Gateway.system, Gateway.mat, Gateway.ec)

  private def feed(id: String, url: String, extra: JsObject = Json.obj()) = {
    val body  = Json.obj("id" -> id, "name" -> id, "enabled" -> true, "url" -> url, "trusted_keys" -> Json.arr(publicKey(signer))) ++ extra
    val saved =
      if (ext.states.ruleFeed(id).isEmpty) Gateway.post("/apis/waf.extensions.cloud-apim.com/v1/rule-feeds", body)
      else Gateway.await(Gateway.admin(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id").put(Json.stringify(body)))
    assert(saved.status < 300, saved.body)
    await(ext.syncStates())
    ext.states.ruleFeed(id).get
  }

  test("a signed bundle is installed as a managed ruleset a WAF config blocks with, and replaced by a newer one") {
    val id      = s"rule-feed_it_${System.nanoTime()}"
    val v1      = serve(envelope(bundle("2026.10.06-1", 1000L, lfiPack()), signer))
    val v2      = serve(envelope(bundle("2026.10.06-2", 2000L, lfiPack(Seq("""SecRule ARGS "@contains /etc/shadow" "id:9100002,phase:2,deny,status:403""""))), signer))
    val backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    var route: Option[otoroshi.next.models.NgRoute] = None
    var config: Option[String]                      = None
    try {
      val state1  = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${v1.port}/bundle")))
      assertEquals(state1.active.map(_.version), Some("2026.10.06-1"), s"${state1.lastError}")
      val managed = ext.feeds.managedId(id, "lfi-guard")
      val rs      = ext.states.ruleset(managed)
      assertEquals(rs.map(_.metadata.get("feed_version")), Some(Some("2026.10.06-1")))
      assertEquals(rs.map(_.rules.size), Some(1))

      config = Some(Gateway.createWafConfig(Json.obj(
        "id" -> s"waf-config_feed_${System.nanoTime()}", "name" -> "feed-it", "description" -> "", "enabled" -> true, "block" -> true,
        "inspect_input_body" -> true, "inspect_output_body" -> false, "input_body_limit" -> Json.toJson(Option.empty[Long]),
        "output_body_limit" -> Json.toJson(Option.empty[Long]), "output_body_mimetypes" -> Json.arr(),
        "oversize_body_action" -> "inspect_prefix", "rulesets" -> Json.arr(managed), "rules" -> Json.arr("SecRuleEngine On")
      )))
      await(ext.syncStates())
      route = Some(Gateway.createRoute("feed-it", backend.port, Seq(NgPluginInstance(NgPluginHelper.pluginId[CloudApimWaf], config = NgPluginInstanceConfig(Json.obj("ref" -> config.get))))))
      assertEquals(Gateway.call(route.get, "/file?f=../../etc/passwd").status, 403)
      assertEquals(Gateway.call(route.get, "/file?f=report.pdf").status, 200)

      val state2 = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${v2.port}/bundle")))
      assertEquals(state2.active.map(_.version), Some("2026.10.06-2"))
      assertEquals(state2.previous.map(_.version), Some("2026.10.06-1"))
      assertEquals(ext.states.ruleset(managed).map(_.rules.size), Some(2), "the same ruleset id carries the new version")

      val back = await(ext.feeds.rollback(ext.states.ruleFeed(id).get))
      assertEquals(back.map(_.active.map(_.version)), Right(Some("2026.10.06-1")))
      assertEquals(ext.states.ruleset(managed).map(_.rules.size), Some(1))
      val again = await(ext.feeds.refresh(ext.states.ruleFeed(id).get))
      assertEquals(again.active.map(_.version), Some("2026.10.06-1"), "a version rolled back from is not installed again")
      assert(again.lastError.exists(_.contains("rolled back")), s"${again.lastError}")
    } finally {
      route.foreach(Gateway.deleteRoute)
      config.foreach(Gateway.deleteWafConfig)
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      v1.stop(); v2.stop(); backend.stop()
    }
  }

  test("a bundle signed by a stranger, an older one, one whose pack tests fail, or one naming an unknown preset, is never installed") {
    val id       = s"rule-feed_it_${System.nanoTime()}"
    val good     = serve(envelope(bundle("v5", 5000L, lfiPack()), signer))
    val stranger = serve(envelope(bundle("v6", 6000L, lfiPack()), keys()))
    val older    = serve(envelope(bundle("v4", 4000L, lfiPack()), signer))
    val failing  = serve(envelope(bundle("v7", 7000L, lfiPack(expectOnTraversal = "pass")), signer))
    val typo     = serve(envelope(bundle("v8", 8000L, lfiPack(Seq("@import_preset csr"))), signer))
    try {
      assertEquals(await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${good.port}/b"))).active.map(_.version), Some("v5"))
      Seq(stranger -> "no signature", older -> "older than", failing -> "refused: pack 'lfi-guard'", typo -> "unknown preset 'csr'").foreach { case (server, why) =>
        val state = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${server.port}/b")))
        assertEquals(state.active.map(_.version), Some("v5"), why)
        assert(state.lastError.exists(_.contains(why)), s"$why: ${state.lastError}")
      }
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      Seq(good, stranger, older, failing, typo).foreach(_.stop())
    }
  }

  test("a bundle signed for another feed is not installed, unless the feed asks for it") {
    val id    = s"rule-feed_it_${System.nanoTime()}"
    def of(name: String, version: String, at: Long) = serve(envelope(bundle(version, at, lfiPack()) ++ Json.obj("feed" -> name), signer))
    val ours  = of("patches", "v1", 1000L)
    val other = of("packs", "v2", 2000L)
    val bare  = of("", "v3", 3000L)
    def refresh(server: TestBackend, name: String = "") = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${server.port}/b", Json.obj("bundle_feed" -> name))))
    try {
      val first = refresh(other, "patches")
      assertEquals(first.active, None)
      assert(first.lastError.exists(_.contains("a bundle of the feed 'packs'")), s"${first.lastError}")

      assertEquals(refresh(ours, "patches").active.map(_.version), Some("v1"))
      // nothing is asked for: what is in place says which feed it is
      Seq(other, bare).foreach { server =>
        val swapped = refresh(server)
        assertEquals(swapped.active.map(_.version), Some("v1"))
        assert(swapped.lastError.exists(_.contains("takes those of 'patches'")), s"${swapped.lastError}")
      }

      assertEquals(refresh(other, "packs").active.map(_.version), Some("v2"), "the feed was changed on purpose")
      val back = await(ext.feeds.rollback(ext.states.ruleFeed(id).get))
      assert(back.left.exists(_.contains("a bundle of the feed 'patches'")), s"$back")
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      Seq(ours, other, bare).foreach(_.stop())
    }
  }

  test("a feed that redirects takes its headers along on its own server only, and an endless one is given up") {
    val id     = s"rule-feed_it_${System.nanoTime()}"
    val signed = envelope(bundle("v1", 1000L, lfiPack()), signer).getBytes("UTF-8")
    val keys   = new java.util.concurrent.ConcurrentHashMap[String, String]()
    def server(answer: com.sun.net.httpserver.HttpExchange => Unit) = {
      val s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
      s.createContext("/", { exchange =>
        keys.put(s"${exchange.getLocalAddress.getPort}${exchange.getRequestURI}", Option(exchange.getRequestHeaders.getFirst("X-License-Key")).getOrElse("none"))
        try answer(exchange)
        catch { case _: java.io.IOException => () }
        finally exchange.close()
      })
      s.start()
      s
    }
    val cdn    = server { exchange =>
      exchange.sendResponseHeaders(200, 0L)
      if (exchange.getRequestURI.getPath == "/endless") (1 to 40).foreach(_ => exchange.getResponseBody.write(new Array[Byte](1024 * 1024)))
      else exchange.getResponseBody.write(signed)
    }
    val origin = server { exchange =>
      val to = exchange.getRequestURI.getPath match {
        case "/feed" => "/feed/latest"
        case "/big"  => s"http://127.0.0.1:${cdn.getAddress.getPort}/endless"
        case _       => s"http://127.0.0.1:${cdn.getAddress.getPort}/bundle"
      }
      exchange.getResponseHeaders.add("Location", to)
      exchange.sendResponseHeaders(302, -1L)
    }
    val (from, to) = (origin.getAddress.getPort, cdn.getAddress.getPort)
    val licence    = Json.obj("headers" -> Json.obj("X-License-Key" -> "s3cret"))
    try {
      val state = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:$from/feed", licence)))
      assertEquals(state.active.map(_.version), Some("v1"), s"${state.lastError}")
      assertEquals((keys.get(s"$from/feed"), keys.get(s"$from/feed/latest"), keys.get(s"$to/bundle")), ("s3cret", "s3cret", "none"))

      val big = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:$from/big", licence)))
      assert(big.lastError.exists(_.contains("more than")), s"${big.lastError}")
      assertEquals(big.active.map(_.version), Some("v1"))
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      origin.stop(0); cdn.stop(0)
    }
  }

  test("a promotion delay stages a version until it is promoted") {
    val id     = s"rule-feed_it_${System.nanoTime()}"
    val server = serve(envelope(bundle("v1", 1000L, lfiPack()), signer))
    try {
      val staged = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${server.port}/b", Json.obj("promotion_delay_seconds" -> 3600))))
      assertEquals((staged.active.map(_.version), staged.pending.map(_.version)), (None, Some("v1")))
      assertEquals(ext.states.ruleset(ext.feeds.managedId(id, "lfi-guard")), None, "nothing is installed while it waits")
      val promoted = await(ext.feeds.promote(ext.states.ruleFeed(id).get))
      assertEquals(promoted.map(_.active.map(_.version)), Right(Some("v1")))
      assert(ext.states.ruleset(ext.feeds.managedId(id, "lfi-guard")).isDefined)
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      server.stop()
    }
  }

  test("a version whose key is not trusted anymore is not installed, neither from its delay nor by a rollback") {
    val id      = s"rule-feed_it_${System.nanoTime()}"
    val next    = keys()
    val delay   = Json.obj("promotion_delay_seconds" -> 3600)
    val rotated = Json.obj("trusted_keys" -> Json.arr(publicKey(next)))
    val servers = Seq(
      envelope(bundle("v1", 1000L, lfiPack()), signer),
      envelope(bundle("v2", 2000L, lfiPack()), signer, next),
      envelope(bundle("v3", 3000L, lfiPack()), signer)
    ).map(serve)
    def at(version: Int, extra: JsObject = Json.obj()) = feed(id, s"http://127.0.0.1:${servers(version - 1).port}/b", extra)
    def installed = ruleset(id, "lfi-guard").flatMap(_.metadata.get("feed_version"))
    try {
      await(ext.feeds.refresh(at(1, delay)))
      val revoked = await(ext.feeds.promote(at(1, delay ++ rotated)))
      assert(revoked.left.exists(_.contains("still trusted")), s"$revoked")
      assertEquals(installed, None)
      val after   = await(ext.feeds.state(id))
      assertEquals(after.pending.map(_.version), None, "it is not tried again at every tick")
      assert(after.lastError.exists(_.contains("still trusted")), s"${after.lastError}")

      await(ext.feeds.refresh(at(1)))
      assertEquals(installed, Some("v1"), "its key is trusted again")

      // two signatures: the key it was checked with is gone, the feed still serves it with one that is trusted
      await(ext.feeds.refresh(at(2, delay)))
      val waiting = await(ext.feeds.refresh(at(2, delay ++ rotated)))
      assertEquals(waiting.pending.map(_.version), Some("v2"))
      val kept    = await(ext.feeds.promote(at(2, delay ++ rotated)))
      assertEquals(kept.map(_.active.map(_.version)), Right(Some("v2")))
      assertEquals(installed, Some("v2"))

      val back    = await(ext.feeds.rollback(at(2, rotated)))
      assert(back.left.exists(_.contains("still trusted")), s"$back")
      assertEquals(installed, Some("v2"))

      // the signature is not asked for by a feed that takes unsigned bundles
      await(ext.feeds.refresh(at(3, delay)))
      val open    = await(ext.feeds.promote(at(3, delay ++ rotated ++ Json.obj("allow_unsigned" -> true))))
      assertEquals(open.map(_.active.map(_.version)), Right(Some("v3")))
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      servers.foreach(_.stop())
    }
  }

  /** A second pack, refusing a scanner by its user agent. */
  private def scannerPack(expectOnScanner: String = "block"): JsObject = Json.obj(
    "id"    -> "scanner-guard",
    "name"  -> "Scanner guard",
    "rules" -> Json.arr("""SecRule REQUEST_HEADERS:User-Agent "@contains sqlmap" "id:9100010,phase:1,deny,status:403""""),
    "tests" -> Json.arr(Json.obj("name" -> "scanner", "request" -> Json.obj("uri" -> "/", "headers" -> Json.obj("User-Agent" -> "sqlmap")), "expect" -> expectOnScanner))
  )

  /** Read from the store: a sync of the state that started before an install puts back, for a while, what was there. */
  private def ruleset(feedId: String, packId: String): Option[WafRuleset] = {
    val key = s"${Gateway.instance.env.storageRoot}:extensions:${ext.id.cleanup}:wafrulesets:${ext.feeds.managedId(feedId, packId)}"
    await(Gateway.instance.env.datastores.redis.get(key)).map(bs => WafRuleset.format.reads(Json.parse(bs.utf8String)).get)
  }

  /** Which packs of a feed have a ruleset, and whether it is on. */
  private def packs(feedId: String): Map[String, Boolean] =
    Seq("lfi-guard", "scanner-guard").flatMap(p => ruleset(feedId, p).map(r => p -> r.enabled)).toMap

  /** Writes a ruleset the way an operator does, without waiting for the state to see it. */
  private def write(ruleset: WafRuleset): Unit = {
    val res = Gateway.await(Gateway.admin(s"/apis/waf.extensions.cloud-apim.com/v1/waf-rulesets/${ruleset.id}").put(Json.stringify(ruleset.json)))
    assert(res.status < 300, res.body)
  }

  test("the rulesets of a feed are in its tenant and teams, those installed before included") {
    val id     = s"rule-feed_it_${System.nanoTime()}"
    val server = serve(envelope(bundle("v1", 1000L, lfiPack()), signer))
    val url    = s"http://127.0.0.1:${server.port}/b"
    val acme   = Json.obj("_loc" -> Json.obj("tenant" -> "acme", "teams" -> Json.arr("blue")))
    try {
      val there = feed(id, url, acme)
      assertEquals(there.location.tenant.value, "acme")
      await(ext.feeds.refresh(there))
      assertEquals(ruleset(id, "lfi-guard").map(_.location), Some(there.location))

      // what a version before this one left: the ruleset in the default tenant, and nothing about it in the state
      val key   = s"${Gateway.instance.env.storageRoot}:extensions:${ext.id.cleanup}:rulefeeds:state:$id"
      val redis = Gateway.instance.env.datastores.redis
      val state = Json.parse(await(redis.get(key)).get.utf8String).as[JsObject]
      await(redis.set(key, Json.stringify(state - "applied" ++ Json.obj("active" -> ((state \ "active").as[JsObject] - "checked")))))
      write(ruleset(id, "lfi-guard").get.copy(location = otoroshi.models.EntityLocation.default, rules = Seq("SecRuleEngine On")))
      await(ext.feeds.refresh(there))
      assertEquals(ruleset(id, "lfi-guard").map(r => (r.location, r.enabled)), Some((there.location, true)))
      assertEquals(ruleset(id, "lfi-guard").map(_.rules), Some(Seq("SecRuleEngine On")), "an edit lasts until the next version")

      val moved = feed(id, url, Json.obj("_loc" -> Json.obj("tenant" -> "acme", "teams" -> Json.arr("red"))))
      await(ext.feeds.refresh(moved))
      assertEquals(ruleset(id, "lfi-guard").map(_.location), Some(moved.location))
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      server.stop()
    }
  }

  test("a change of the packs is applied to the version installed") {
    val id     = s"rule-feed_it_${System.nanoTime()}"
    val server = serve(envelope(bundle("v1", 1000L, lfiPack(), scannerPack()), signer))
    val url    = s"http://127.0.0.1:${server.port}/b"
    try {
      await(ext.feeds.refresh(feed(id, url, Json.obj("packs" -> Json.arr("lfi-guard")))))
      assertEquals(packs(id), Map("lfi-guard" -> true))

      val both = await(ext.feeds.refresh(feed(id, url)))
      assertEquals(packs(id), Map("lfi-guard" -> true, "scanner-guard" -> true))
      assertEquals((both.active.map(_.version), both.previous, both.lastError), (Some("v1"), None, None), "it is the same version")

      await(ext.feeds.refresh(feed(id, url, Json.obj("packs" -> Json.arr("scanner-guard")))))
      assertEquals(packs(id), Map("lfi-guard" -> false, "scanner-guard" -> true))
      assertEquals(ruleset(id, "lfi-guard").flatMap(_.metadata.get("retired_in")), Some("v1"))

      await(ext.feeds.refresh(feed(id, url)))
      assertEquals(packs(id), Map("lfi-guard" -> true, "scanner-guard" -> true), "a pack asked for again is back")

      // left out, then switched on by hand: another change of the feed does not switch it off again
      val scanner = Json.obj("packs" -> Json.arr("scanner-guard"))
      await(ext.feeds.refresh(feed(id, url, scanner)))
      write(ruleset(id, "lfi-guard").get.copy(enabled = true))
      await(ext.feeds.refresh(feed(id, url, scanner ++ Json.obj("_loc" -> Json.obj("tenant" -> "default", "teams" -> Json.arr("blue"))))))
      assertEquals(packs(id), Map("lfi-guard" -> true, "scanner-guard" -> true))
      await(ext.feeds.refresh(feed(id, url)))
      assertEquals(ruleset(id, "lfi-guard").flatMap(_.metadata.get("retired_in")), None)

      // the feed does not answer anymore: it is not asked for what is already here
      server.stop()
      feed(id, url, Json.obj("packs" -> Json.arr("lfi-guard")))
      val deadline = System.currentTimeMillis() + 75000L
      while (packs(id).getOrElse("scanner-guard", false) && System.currentTimeMillis() < deadline) Thread.sleep(500L)
      assertEquals(packs(id), Map("lfi-guard" -> true, "scanner-guard" -> false))
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      server.stop()
    }
  }

  test("a change of the packs installs nothing that was not checked, and does not take the rules away for a typo") {
    val id      = s"rule-feed_it_${System.nanoTime()}"
    val next    = keys()
    val v1      = serve(envelope(bundle("v1", 1000L, lfiPack(), scannerPack(expectOnScanner = "pass")), signer))
    val v2      = serve(envelope(bundle("v2", 2000L, lfiPack(), scannerPack()), signer, next))
    val v3      = serve(envelope(bundle("v3", 3000L, lfiPack(), scannerPack(expectOnScanner = "pass")), next))
    // other content under the name of the second version, signed by the other key only
    val v2bis   = serve(envelope(bundle("v2", 2001L, lfiPack(), scannerPack()), next))
    val urls    = Seq(v1, v2, v3, v2bis).map(s => s"http://127.0.0.1:${s.port}/b")
    val only    = Json.obj("packs" -> Json.arr("lfi-guard"))
    val rotated = Json.obj("trusted_keys" -> Json.arr(publicKey(next)))
    try {
      // the pack left out fails its tests, which nobody ran when the version was installed
      assertEquals(await(ext.feeds.refresh(feed(id, urls(0), only))).active.map(_.version), Some("v1"))
      val failing = await(ext.feeds.refresh(feed(id, urls(0))))
      assert(failing.lastError.exists(_.contains("refused: pack 'scanner-guard'")), s"${failing.lastError}")
      assertEquals(packs(id), Map("lfi-guard" -> true))

      // the same by going back to a version whose pack was left out
      await(ext.feeds.refresh(feed(id, urls(1), only)))
      val back = await(ext.feeds.rollback(feed(id, urls(1))))
      assert(back.left.exists(_.contains("refused: pack 'scanner-guard'")), s"$back")
      assertEquals(ruleset(id, "lfi-guard").flatMap(_.metadata.get("feed_version")), Some("v2"))
      assertEquals(packs(id), Map("lfi-guard" -> true))

      // a pack of a version signed by a key that is not trusted anymore: what is served now is not what is installed
      val untrusted = await(ext.feeds.refresh(feed(id, urls(3), rotated)))
      assert(untrusted.lastError.exists(_.contains("still trusted")), s"${untrusted.lastError}")
      assertEquals(packs(id), Map("lfi-guard" -> true))

      // a pack asked for while a version waits
      val waiting = await(ext.feeds.refresh(feed(id, urls(2), only ++ rotated ++ Json.obj("promotion_delay_seconds" -> 3600))))
      assertEquals(waiting.pending.map(_.version), Some("v3"))
      val promoted = await(ext.feeds.promote(feed(id, urls(2), rotated ++ Json.obj("promotion_delay_seconds" -> 3600))))
      assert(promoted.left.exists(_.contains("refused: pack 'scanner-guard'")), s"$promoted")
      assertEquals(ruleset(id, "lfi-guard").flatMap(_.metadata.get("feed_version")), Some("v2"))
      assertEquals(packs(id), Map("lfi-guard" -> true))

      // no pack of the version has that name
      val typo = await(ext.feeds.refresh(feed(id, urls(1), Json.obj("packs" -> Json.arr("lfi-gaurd")))))
      assert(typo.lastError.exists(_.contains("lfi-gaurd")), s"${typo.lastError}")
      assertEquals(packs(id), Map("lfi-guard" -> true))
      val fixed = await(ext.feeds.refresh(feed(id, urls(1), Json.obj("packs" -> Json.arr("scanner-guard")))))
      assertEquals((fixed.lastError, packs(id)), (None, Map("lfi-guard" -> false, "scanner-guard" -> true)))
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      Seq(v1, v2, v3, v2bis).foreach(_.stop())
    }
  }

  test("a ruleset switched off by hand stays off, one its feed switched off comes back with its pack") {
    val id      = s"rule-feed_it_${System.nanoTime()}"
    val servers = Seq(
      bundle("v1", 1000L, lfiPack(), scannerPack()),
      bundle("v2", 2000L, lfiPack(Seq("""SecRule ARGS "@contains /etc/shadow" "id:9100002,phase:2,deny,status:403""""))),
      bundle("v3", 3000L, lfiPack(), scannerPack())
    ).map(b => serve(envelope(b, signer)))
    def install(version: Int) = await(ext.feeds.refresh(feed(id, s"http://127.0.0.1:${servers(version - 1).port}/b")))
    try {
      install(1)
      write(ruleset(id, "lfi-guard").get.copy(enabled = false))
      install(2)
      assertEquals(packs(id), Map("lfi-guard" -> false, "scanner-guard" -> false))
      assertEquals(ruleset(id, "lfi-guard").map(r => (r.metadata.get("feed_version"), r.rules.size)), Some((Some("v2"), 2)), "off, and up to date")
      install(3)
      assertEquals(packs(id), Map("lfi-guard" -> false, "scanner-guard" -> true))
      await(ext.feeds.rollback(ext.states.ruleFeed(id).get))
      assertEquals(packs(id), Map("lfi-guard" -> false, "scanner-guard" -> false))

      write(ruleset(id, "lfi-guard").get.copy(enabled = true))
      await(ext.feeds.rollback(ext.states.ruleFeed(id).get))
      assertEquals(packs(id), Map("lfi-guard" -> true, "scanner-guard" -> true), "switched on again by hand, it stays on")
    } finally {
      Gateway.delete(s"/apis/waf.extensions.cloud-apim.com/v1/rule-feeds/$id")
      servers.foreach(_.stop())
    }
  }
}
