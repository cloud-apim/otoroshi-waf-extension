package com.cloud.apim.otoroshi.extensions.waf.reputation

import com.cloud.apim.otoroshi.extensions.waf.entities.CrowdSecBouncer
import play.api.libs.json.JsValue

import java.net.ConnectException
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

class CrowdSecClientSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global

  private val bouncer = CrowdSecBouncer(
    id = "b",
    name = "a bouncer",
    apiKey = "a-key",
    pushEnabled = true,
    pushMachineId = "a-machine",
    pushPassword = "a-password",
    pushMaxBatch = 2
  )

  private def await[A](f: Future[A]): A = Await.result(f, 10.seconds)

  private class Setup(answer: HttpCall => Future[HttpResult]) {
    val http     = new ScriptedHttp(answer)
    val registry = new ReputationRegistry()
    val client   = new CrowdSecClient(http, registry, play.api.Logger("crowdsec-test"))
    def store: CrowdSecStore                 = registry.crowdSecStore("b")
    def pull(): Either[String, Int]          = await(client.pull(bouncer))
    def flush(): Either[String, Int]         = await(client.flush(bouncer))
    def detect(ips: String*): Unit           = ips.foreach(ip => client.enqueue(bouncer, CrowdSecSignal(ip, "a detection")))
    def pushes: List[Set[String]]            = http.calls.filter(_.url.endsWith("/v1/alerts")).map { call =>
      call.body.get.as[Seq[JsValue]].map(a => (a \ "source" \ "value").as[String]).toSet
    }
  }

  // -----------------------------------------------------------------------------------------------
  // pull
  // -----------------------------------------------------------------------------------------------

  private def ban(ip: String): String = s"""{"new":[{"id":1,"origin":"cscli","type":"ban","scope":"Ip","value":"$ip","duration":"4h","scenario":"test"}],"deleted":[]}"""

  private class Lapi {
    @volatile var body = ban("203.0.113.10")
    val setup          = new Setup(_ => Future.successful(ScriptedHttp.result(200, body)))
    def startups: List[Boolean] = setup.http.calls.map(_.url.endsWith("startup=true"))
  }

  private val unreadable = Seq(
    "a page of a proxy"       -> "<html>please sign in</html>",
    "nothing"                 -> "",
    "an answer cut short"     -> ban("203.0.113.11").dropRight(20),
    "json that is no delta"   -> """["203.0.113.11"]""",
    "the error of a proxy"    -> """{"message":"upstream is starting"}""",
    "lists that are not some" -> """{"new":"soon","deleted":[]}"""
  )

  unreadable.foreach { case (what, body) =>

    test(s"$what in place of the full list is an error, and the full list is asked for again") {
      val lapi = new Lapi()
      lapi.body = body
      assert(lapi.setup.pull().isLeft)
      assert(!lapi.setup.store.initialized)
      assert(lapi.setup.store.lastError.isDefined)
      lapi.body = ban("203.0.113.10")
      assertEquals(lapi.setup.pull(), Right(1))
      assertEquals(lapi.startups, List(true, true))
      assert(lapi.setup.store.lookup("203.0.113.10").isDefined)
      assertEquals(lapi.setup.store.lastError, None)
    }

    test(s"$what in place of a delta is an error, and the mirror keeps what it has") {
      val lapi = new Lapi()
      assertEquals(lapi.setup.pull(), Right(1))
      lapi.body = body
      assert(lapi.setup.pull().isLeft)
      assert(lapi.setup.store.lastError.isDefined)
      assert(lapi.setup.store.initialized)
      assert(lapi.setup.store.lookup("203.0.113.10").isDefined)
    }
  }

  test("a delta with nothing in it is not an error, however it is written") {
    val lapi = new Lapi()
    lapi.setup.pull()
    Seq("""{"new":[],"deleted":[]}""", """{"new":null,"deleted":null}""", """{"deleted":[]}""", "{}").foreach { body =>
      lapi.body = body
      assertEquals(lapi.setup.pull(), Right(1), body)
      assertEquals(lapi.setup.store.lastError, None)
    }
  }

  // -----------------------------------------------------------------------------------------------
  // push
  // -----------------------------------------------------------------------------------------------

  private val login = Future.successful(ScriptedHttp.result(200, """{"token":"a-token"}"""))

  /** A Local API that gives `alerts` for a push, and lets every login in unless told otherwise. */
  private def pushing(alerts: () => Future[HttpResult], logins: () => Future[HttpResult] = () => login) =
    new Setup(call => if (call.url.endsWith("/v1/watchers/login")) logins() else alerts())

  private val stored  = Future.successful(ScriptedHttp.result(201, """["1"]"""))
  private val refused = Future.failed(new ConnectException("connection refused"))

  Seq(
    "a Local API in error"      -> (() => Future.successful(ScriptedHttp.result(500, "database is locked"))),
    "a Local API out of reach"  -> (() => refused),
    "a token that is no longer" -> (() => Future.successful(ScriptedHttp.result(401, "token is expired")))
  ).foreach { case (what, failure) =>
    test(s"the alerts survive $what") {
      var answer = failure
      val s      = pushing(() => answer())
      s.detect("203.0.113.1", "203.0.113.2")
      assert(s.flush().isLeft)
      assertEquals(s.client.pendingPushes("b"), 2)
      answer = () => stored
      assertEquals(s.flush(), Right(2))
      assertEquals(s.pushes.last, Set("203.0.113.1", "203.0.113.2"))
      assertEquals(s.client.pendingPushes("b"), 0)
    }
  }

  Seq(
    "refused"      -> (() => Future.successful(ScriptedHttp.result(403, "wrong password"))),
    "out of reach" -> (() => refused),
    "without a token in the answer" -> (() => Future.successful(ScriptedHttp.result(200, "<html>please sign in</html>")))
  ).foreach { case (what, failure) =>
    test(s"the alerts survive a login $what") {
      var logins = failure
      val s      = pushing(() => stored, () => logins())
      s.detect("203.0.113.1")
      assert(s.flush().isLeft)
      assertEquals(s.pushes, Nil)
      assertEquals(s.client.pendingPushes("b"), 1)
      assert(!s.client.isPushDue(bouncer, System.currentTimeMillis()), "the next try waits for the push interval")
      logins = () => login
      assertEquals(s.flush(), Right(1))
      assertEquals(s.pushes, List(Set("203.0.113.1")))
    }
  }

  Seq(400, 422).foreach { status =>
    test(s"alerts the Local API finds wrong ($status) are not sent again") {
      val s = pushing(() => Future.successful(ScriptedHttp.result(status, "validation failure")))
      s.detect("203.0.113.1", "203.0.113.2", "203.0.113.3")
      assert(s.flush().isLeft)
      assertEquals(s.client.pendingPushes("b"), 1, "what was not in the push still waits")
    }
  }

  test("what was detected first is pushed first, after a failure too") {
    var up = false
    val s  = pushing(() => if (up) stored else refused)
    s.detect("203.0.113.1", "203.0.113.2", "203.0.113.3")
    assert(s.flush().isLeft)
    s.detect("203.0.113.4")
    up = true
    s.flush()
    s.flush()
    assertEquals(s.pushes.drop(1), List(Set("203.0.113.1", "203.0.113.2"), Set("203.0.113.3", "203.0.113.4")))
  }

  test("a batch put back never makes the queue larger than its bound") {
    val answer = scala.concurrent.Promise[HttpResult]()
    val s      = pushing(() => answer.future)
    s.detect((1 to 8).map(i => s"203.0.113.$i")*)
    assertEquals(s.client.pendingPushes("b"), 8)
    val flush  = s.client.flush(bouncer)
    s.detect((9 to 12).map(i => s"203.0.113.$i")*)
    answer.failure(new ConnectException("connection reset"))
    assert(await(flush).isLeft)
    assertEquals(s.client.pendingPushes("b"), 8)
  }

  // -----------------------------------------------------------------------------------------------
  // addresses
  // -----------------------------------------------------------------------------------------------

  private def decision(value: String, scope: String = "Ip") = CrowdSecDecision(1L, "crowdsec", "ban", scope, value, "4h", "test")

  test("an ipv6 decision matches its address however either is written") {
    val spellings = Seq("2001:db8::1", "2001:db8:0:0:0:0:0:1", "2001:DB8::0001")
    for (written <- spellings; seen <- spellings; removed <- spellings) {
      val store = new CrowdSecStore()
      store.applyDelta(Seq(decision(written)), Seq.empty)
      assert(store.lookup(seen).isDefined, s"$written / $seen")
      assert(store.lookup("2001:db8::2").isEmpty)
      store.applyDelta(Seq.empty, Seq(decision(removed)))
      assert(store.lookup(seen).isEmpty, s"$written / $seen / $removed")
      assertEquals(store.size, 0)
    }
  }

  test("an ipv4 address mapped in ipv6 is the ipv4 address, for a decision on it or on its range") {
    val mapped = Seq("::ffff:203.0.113.7", "::ffff:cb00:7107", "0:0:0:0:0:ffff:cb00:7107")
    mapped.foreach { spelling =>
      val byAddress = new CrowdSecStore()
      byAddress.applyDelta(Seq(decision("203.0.113.7")), Seq.empty)
      assert(byAddress.lookup(spelling).isDefined, spelling)
      val byMapped  = new CrowdSecStore()
      byMapped.applyDelta(Seq(decision(spelling)), Seq.empty)
      assert(byMapped.lookup("203.0.113.7").isDefined, spelling)
      val byRange   = new CrowdSecStore()
      byRange.applyDelta(Seq(decision("203.0.113.0/24", "Range")), Seq.empty)
      assert(byRange.lookup(spelling).isDefined, spelling)
      assert(byRange.lookup("::ffff:203.0.114.7").isEmpty)
    }
  }

  test("an ipv6 range matches an address however it is written") {
    val store = new CrowdSecStore()
    store.applyDelta(Seq(decision("2001:db8::/32", "Range")), Seq.empty)
    assert(store.lookup("2001:db8:0:0:0:0:0:1").isDefined)
    assert(store.lookup("2001:db9:0:0:0:0:0:1").isEmpty)
  }

  test("a value that is not an address is compared as it is, and never resolved") {
    val store = new CrowdSecStore()
    store.applyDelta(Seq(decision("localhost"), decision("FR", "Country")), Seq.empty)
    assert(store.lookup("127.0.0.1").isEmpty)
    assert(store.lookup("0:0:0:0:0:0:0:1").isEmpty)
    assertEquals(store.size, 2)
    store.applyDelta(Seq.empty, Seq(decision("FR", "Country")))
    assertEquals(store.size, 1)
  }
}
