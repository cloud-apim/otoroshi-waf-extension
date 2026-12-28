package com.cloud.apim.otoroshi.extensions.waf.reputation

import com.cloud.apim.otoroshi.extensions.waf.entities.{AsnDatabase, ThreatFeed}

import java.net.ConnectException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.util.{Success, Try}

/** Answers what it is told to, and keeps what it was asked. */
class ScriptedHttp(answer: HttpCall => Future[HttpResult]) extends ReputationHttpClient {
  val asked = new CopyOnWriteArrayList[HttpCall]()
  def calls: List[HttpCall] = asked.asScala.toList
  override def call(request: HttpCall): Future[HttpResult] = {
    asked.add(request)
    answer(request)
  }
}

object ScriptedHttp {
  def result(status: Int, body: String, headers: (String, String)*): HttpResult =
    HttpResult(status, body.getBytes(StandardCharsets.UTF_8), headers.map { case (k, v) => k -> Seq(v) }.toMap)
}

/** A list on a web server: a new version each time it is published, and a `304` for who already has it. */
class PublishedList(withEtag: Boolean, withLastModified: Boolean) {

  @volatile private var version = 0
  @volatile private var body    = ""
  @volatile var down            = false

  private def date(v: Int): String = f"Thu, $v%02d Jan 2026 00:00:00 GMT"

  def publish(entries: String*): Unit = {
    body = entries.mkString("\n")
    version += 1
  }

  def answer(call: HttpCall): HttpResult = {
    val asked = call.headers.toMap
    if (down) ScriptedHttp.result(503, "maintenance")
    else if (withEtag && asked.get("If-None-Match").contains(s"\"v$version\"")) ScriptedHttp.result(304, "")
    else if (!withEtag && withLastModified && asked.get("If-Modified-Since").exists(_ >= date(version))) ScriptedHttp.result(304, "")
    else {
      val headers = Seq(
        Option.when(withEtag)("ETag"                  -> s"\"v$version\""),
        Option.when(withLastModified)("Last-Modified" -> date(version))
      ).flatten
      ScriptedHttp.result(200, body, headers*)
    }
  }
}

/** What a redirect takes along, and where it may lead. */
class HttpRedirectsSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global

  private val key  = "X-License-Key" -> "s3cret"
  private val ask  = HttpCall("GET", "https://lists.example.com/bad.txt", Seq(key, "If-None-Match" -> "\"v1\""), None, 5.seconds)

  /** Answers each url with where it leads, and `200` for the last one. */
  private def follow(call: HttpCall, steps: (String, (Int, String))*): (Try[HttpResult], List[HttpCall]) = {
    val http = new ScriptedHttp(asked =>
      Future.successful(steps.toMap.get(asked.url) match {
        case Some((status, to)) => ScriptedHttp.result(status, "", "Location" -> to)
        case None               => ScriptedHttp.result(200, "10.0.0.0/24")
      })
    )
    val res  = Try(Await.result(HttpRedirects.follow(call)(http.call)(r => (r.status, r.header("location"))), 10.seconds))
    (res, http.calls)
  }

  test("a redirect on the same server keeps the headers, another server only gets the neutral ones") {
    val (same, there) = follow(ask, ask.url -> (302, "/v2/bad.txt"))
    assertEquals(same.map(_.status), Success(200))
    assertEquals(there.map(c => (c.url, c.headers.contains(key))), List((ask.url, true), ("https://lists.example.com/v2/bad.txt", true)))

    Seq("https://cdn.example.net/x", "https://lists.example.com:8443/x", "http://lists.example.com/x", "//other.example.com/x").foreach { to =>
      val (res, calls) = follow(ask, ask.url -> (302, to))
      assertEquals(res.map(_.status), Success(200), to)
      assertEquals(calls.last.headers, Seq("If-None-Match" -> "\"v1\""), to)
    }
  }

  test("what was dropped on the way out does not come back with the way back") {
    val (_, calls) = follow(ask, ask.url -> (302, "https://cdn.example.net/x"), "https://cdn.example.net/x" -> (302, "https://lists.example.com/again"))
    assertEquals(calls.map(_.headers.contains(key)), List(true, false, false))
  }

  test("the https side of the same server is the same server") {
    val (_, calls) = follow(ask.copy(url = "http://lists.example.com/bad.txt"), "http://lists.example.com/bad.txt" -> (301, "https://lists.example.com/bad.txt"))
    assert(calls.last.headers.contains(key))
  }

  test("a loop, something that is not http, and a call that follows nothing, stop there") {
    assert(follow(ask, ask.url -> (302, ask.url))._1.isFailure)
    assert(follow(ask, ask.url -> (302, "file:///etc/passwd"))._1.isFailure)
    assert(follow(ask, ask.url -> (302, "http://[not an address"))._1.isFailure)
    val (res, calls) = follow(ask.copy(followRedirects = false), ask.url -> (302, "/v2/bad.txt"))
    assertEquals((res.map(_.status), calls.size), (Success(302), 1))
  }

  test("a body is sent once, to the url it is for") {
    val (res, calls) = follow(ask.copy(method = "POST", body = Some(play.api.libs.json.Json.obj("password" -> "s3cret"))), ask.url -> (307, "/v2"))
    assertEquals((res.map(_.status), calls.size), (Success(307), 1))
  }
}

class FeedRefresherSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global

  private val feed = ThreatFeed(id = "f", name = "a list", url = "https://lists.example.com/bad.txt")

  private def await[A](f: Future[A]): A = Await.result(f, 10.seconds)

  private class Setup(answer: HttpCall => Future[HttpResult]) {
    val http      = new ScriptedHttp(answer)
    val registry  = new ReputationRegistry()
    val refresher = new FeedRefresher(http, registry, play.api.Logger("feeds-test"))
    def refresh(f: ThreatFeed = feed): FeedSnapshot = await(refresher.refresh(f))
    def lists(ip: String): Boolean                  = registry.snapshot("f").exists(_.ranges.contains(ip))
  }

  private def serving(list: PublishedList) = new Setup(call => Future.successful(list.answer(call)))

  private val good  = "10.0.0.0/24"
  private val bad   = "192.168.0.0/16"
  private val later = "172.16.0.0/12"

  Seq(
    ("an ETag", true, false),
    ("only a Last-Modified", false, true),
    ("neither an ETag nor a Last-Modified", false, false)
  ).foreach { case (what, withEtag, withLastModified) =>

    test(s"what was rolled back from stays out until the feed serves something else, with $what") {
      val list = new PublishedList(withEtag, withLastModified)
      val s    = serving(list)
      list.publish(good)
      s.refresh()
      list.publish(bad)
      s.refresh()
      assert(s.lists("192.168.1.1"))

      assert(s.registry.rollbackSnapshot("f").isDefined)
      (1 to 3).foreach { _ =>
        val snapshot = s.refresh()
        assertEquals(snapshot.error, None)
        assert(s.lists("10.0.0.1"), "the list put back is still served")
        assert(!s.lists("192.168.1.1"), "and the one rolled back from is still out")
        assert(!s.refresher.isDue(feed, snapshot.fetchedAt + 60 * 1000L), "the feed was asked, and is not asked again before its interval")
      }

      list.publish(later)
      s.refresh()
      assert(s.lists("172.16.0.1"))
      assert(s.registry.previousSnapshot("f").exists(_.ranges.contains("10.0.0.1")), "with a way back to the good one")
    }

    test(s"the same list served again leaves the rollback point where it is, with $what") {
      val list = new PublishedList(withEtag, withLastModified)
      val s    = serving(list)
      list.publish(good)
      s.refresh()
      list.publish(bad)
      (1 to 3).foreach(_ => s.refresh())
      assert(s.registry.rollbackSnapshot("f").exists(_.ranges.contains("10.0.0.1")))
      s.refresh()
      assert(s.lists("10.0.0.1"))
    }
  }

  test("a list rolled back from does not come back for a new date in its header") {
    val list = new PublishedList(withEtag = true, withLastModified = true)
    val s    = serving(list)
    list.publish("# generated on monday", good)
    s.refresh()
    list.publish("# generated on tuesday", bad)
    s.refresh()
    s.registry.rollbackSnapshot("f")
    list.publish("# generated on wednesday", bad)
    s.refresh()
    assert(s.lists("10.0.0.1"))
    s.refresh()
    assertEquals(s.http.calls.last.headers.toMap.get("If-None-Match"), Some("\"v3\""), "asked about what the feed serves now")
  }

  test("a feed can be rolled back again, once it brought something else") {
    val list = new PublishedList(withEtag = true, withLastModified = false)
    val s    = serving(list)
    list.publish(good)
    s.refresh()
    list.publish(bad)
    s.refresh()
    s.registry.rollbackSnapshot("f")
    assertEquals(s.registry.rollbackSnapshot("f"), None, "one generation is kept, and it is in use")
    s.refresh()
    list.publish(later)
    s.refresh()
    assert(s.registry.rollbackSnapshot("f").exists(_.ranges.contains("10.0.0.1")))
    s.refresh()
    assert(s.lists("10.0.0.1"))
    assert(!s.lists("172.16.0.1"))
  }

  test("a feed that fails after a rollback still keeps out what was rolled back from") {
    val list = new PublishedList(withEtag = true, withLastModified = false)
    val s    = serving(list)
    list.publish(good)
    s.refresh()
    list.publish(bad)
    s.refresh()
    s.registry.rollbackSnapshot("f")
    list.down = true
    assert(s.refresh().error.isDefined)
    list.down = false
    assertEquals(s.refresh().error, None)
    assert(s.lists("10.0.0.1"))
  }

  test("a rollback can be lifted, and made again") {
    val list = new PublishedList(withEtag = true, withLastModified = false)
    val s    = serving(list)
    list.publish(good)
    s.refresh()
    list.publish(bad)
    s.refresh()
    s.registry.rollbackSnapshot("f")
    assertEquals((s.refresh().json \ "rolled_back_from" \ "entries").asOpt[Int], Some(1), "the consoles can tell")
    s.registry.liftRollback("f")
    assertEquals((s.refresh().json \ "rolled_back_from" \ "entries").asOpt[Int], None)
    assert(s.lists("192.168.1.1"))
    assert(s.registry.rollbackSnapshot("f").exists(_.ranges.contains("10.0.0.1")))
    s.refresh()
    assert(s.lists("10.0.0.1"))
  }

  test("a rollback holds against the refresh that was already on its way") {
    val list    = new PublishedList(withEtag = true, withLastModified = false)
    var pending = Option.empty[Promise[Unit]]
    val s       = new Setup(call => pending.fold(Future.unit)(_.future).map(_ => list.answer(call)))
    list.publish(good)
    s.refresh()
    list.publish(bad)
    s.refresh()
    val answered = Promise[Unit]()
    pending = Some(answered)
    val refresh  = s.refresher.refresh(feed)
    s.registry.rollbackSnapshot("f")
    answered.success(())
    await(refresh)
    assert(s.lists("10.0.0.1"))
  }

  test("a feed that failed is tried again soon, without hammering it, and keeps its content") {
    val list = new PublishedList(withEtag = true, withLastModified = false)
    val s    = serving(list)
    list.publish(good)
    s.refresh()
    list.down = true
    val failed = s.refresh()
    assert(failed.error.exists(_.contains("503")))
    assert(s.lists("10.0.0.1"))
    assert(!s.refresher.isDue(feed, failed.fetchedAt + 60 * 1000L), "not hammered")
    assert(s.refresher.isDue(feed, failed.fetchedAt + 6 * 60 * 1000L), "but not left alone for an hour")
  }

  test("a first fetch that fails is tried again soon") {
    val s      = new Setup(_ => Future.failed(new ConnectException("connection refused")))
    val failed = s.refresh()
    assert(failed.error.exists(_.contains("connection refused")))
    assert(!s.refresher.isDue(feed, failed.fetchedAt + 60 * 1000L), "not hammered")
    assert(s.refresher.isDue(feed, failed.fetchedAt + 6 * 60 * 1000L), "but not left empty for an hour")
  }

  test("a feed that refreshes more often than the retry keeps its own pace after a failure") {
    val s        = new Setup(_ => Future.successful(ScriptedHttp.result(503, "")))
    val frequent = feed.copy(refreshIntervalSeconds = 60L)
    val failed   = s.refresh(frequent)
    assert(!s.refresher.isDue(frequent, failed.fetchedAt + 30 * 1000L))
    assert(s.refresher.isDue(frequent, failed.fetchedAt + 60 * 1000L))
  }

  test("a new url is read at once, and asked nothing about what the previous one served") {
    val list = new PublishedList(withEtag = true, withLastModified = true)
    val s    = serving(list)
    list.publish(good)
    val first = s.refresh()
    assert(!s.refresher.isDue(feed, first.fetchedAt + 1000L))

    val moved = feed.copy(url = "https://mirror.example.com/bad.txt")
    assert(s.refresher.isDue(moved, first.fetchedAt + 1000L))
    list.down = true
    val failed = s.refresh(moved)
    assert(s.lists("10.0.0.1"), "the content of the previous url serves until the new one gives something")
    assert(!s.refresher.isDue(moved, failed.fetchedAt + 60 * 1000L), "a new url that fails is not hammered either")

    list.down = false
    s.refresh(moved)
    s.http.calls.filter(_.url == moved.url).foreach { call =>
      assert(!call.headers.exists { case (name, _) => name.startsWith("If-") }, call.toString)
    }
    assert(!s.refresher.isDue(moved, System.currentTimeMillis()))
    s.refresh(moved)
    assertEquals(s.http.calls.last.headers.toMap.get("If-None-Match"), Some("\"v1\""), "conditional again once it has answered")
  }

  test("a rollback to the content of a previous url does not ask for the new one at every tick") {
    val lists = Map(feed.url -> good, "https://mirror.example.com/bad.txt" -> bad)
    val s     = new Setup(call => Future.successful(ScriptedHttp.result(200, lists(call.url), "ETag" -> s"\"${call.url.hashCode}\"")))
    val moved = feed.copy(url = "https://mirror.example.com/bad.txt")
    s.refresh()
    s.refresh(moved)
    s.registry.rollbackSnapshot("f")
    val snapshot = s.refresh(moved)
    assert(s.lists("10.0.0.1"))
    assert(!s.refresher.isDue(moved, snapshot.fetchedAt + 60 * 1000L))
  }
}

class AsnRefresherSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global

  private val db    = AsnDatabase(id = "a", name = "a table", url = "https://asn.example.com/table.tsv", gzip = false)
  private val table = "1.0.0.0\t1.0.0.255\t13335\tUS\tCLOUDFLARENET\n"

  private def await[A](f: Future[A]): A = Await.result(f, 10.seconds)

  private class Setup(answer: HttpCall => Future[HttpResult]) {
    val http      = new ScriptedHttp(answer)
    val registry  = new ReputationRegistry()
    val refresher = new AsnRefresher(http, registry, play.api.Logger("asn-test"))
    def known(ip: String): Option[Int] = registry.asnSnapshot("a").flatMap(_.ranges.get(ip)).map(_.asn)
  }

  test("a table that failed is tried again soon, without hammering its source, and stays in use") {
    var down = false
    val s    = new Setup(_ => Future.successful(if (down) ScriptedHttp.result(503, "") else ScriptedHttp.result(200, table)))
    val good = await(s.refresher.refresh(db))
    assertEquals(good.error, None)
    assert(!s.refresher.isDue(db, good.fetchedAt + 6 * 60 * 1000L))
    down = true
    val failed = await(s.refresher.refresh(db))
    assert(failed.error.exists(_.contains("503")))
    assertEquals(s.known("1.0.0.1"), Some(13335))
    assert(!s.refresher.isDue(db, failed.fetchedAt + 60 * 1000L), "not hammered")
    assert(s.refresher.isDue(db, failed.fetchedAt + 6 * 60 * 1000L), "but not left alone for a day")
  }

  test("a first fetch that fails is tried again soon") {
    val s      = new Setup(_ => Future.failed(new ConnectException("connection refused")))
    val failed = await(s.refresher.refresh(db))
    assert(!s.refresher.isDue(db, failed.fetchedAt + 60 * 1000L), "not hammered")
    assert(s.refresher.isDue(db, failed.fetchedAt + 6 * 60 * 1000L), "but not left empty for a day")
  }

  test("a new url is read at once, and not hammered when it fails") {
    val moved = db.copy(url = "https://mirror.example.com/table.tsv")
    val s     = new Setup(call => Future.successful(if (call.url == moved.url) ScriptedHttp.result(404, "") else ScriptedHttp.result(200, table)))
    val first = await(s.refresher.refresh(db))
    assert(!s.refresher.isDue(db, first.fetchedAt + 1000L))
    assert(s.refresher.isDue(moved, first.fetchedAt + 1000L))
    val failed = await(s.refresher.refresh(moved))
    assertEquals(s.known("1.0.0.1"), Some(13335), "the previous table serves until the new url gives one")
    assert(!s.refresher.isDue(moved, failed.fetchedAt + 60 * 1000L))
    assert(s.refresher.isDue(moved, failed.fetchedAt + 6 * 60 * 1000L))
  }
}
