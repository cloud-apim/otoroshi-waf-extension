package com.cloud.apim.otoroshi.extensions.waf.objects

import com.cloud.apim.otoroshi.extensions.waf.security.{ClientIdentity, InMemorySharedStateStore}
import com.cloud.apim.otoroshi.extensions.waf.traffic.TrafficSettings
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.{CloudApimObjectGuard, CloudApimObjectGuardConfig}
import play.api.libs.json.Json

import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * BEH-1 and BEH-2 on a clock this suite drives: which object a path names, a walk through
 * identifiers, mostly refused requests, a surge before and after a pace is learned, and a budget of
 * distinct objects that re-reading does not spend.
 */
class ObjectsSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global
  private def await[A](f: Future[A]): A = Await.result(f, 5.seconds)

  private val settings = ObjectSettings(
    surge = TrafficSettings(bucketSeconds = 60, learningBuckets = 10, warmupBuckets = 3, surgeFactor = 5.0),
    surgeFloor = 10.0,
    warmupCeiling = 50.0,
    sequentialMin = 20,
    sequentialWindowMillis = 600000L,
    sequentialMaxGap = 3L,
    enumerationMin = 10,
    enumerationRatio = 0.5,
    enumerationWindowMillis = 300000L
  )

  test("a template names the object by its parameters, for its methods, with a trailing * for the rest") {
    val orders = ObjectTemplate("/api/orders/{id}", name = "order", methods = Seq("GET"))
    assertEquals(orders.resolve("GET", ObjectPaths.split("/api/orders/42")), Some(ObjectRef("order", "42")))
    assertEquals(orders.resolve("DELETE", ObjectPaths.split("/api/orders/42")), None)
    assertEquals(orders.resolve("GET", ObjectPaths.split("/api/orders/42/lines")), None)
    assertEquals(orders.resolve("GET", ObjectPaths.split("/api/invoices/42")), None)
    val lines  = ObjectTemplate("/users/{user}/orders/{order}/*")
    assertEquals(lines.resolve("POST", ObjectPaths.split("/users/7/orders/9/lines/3?x=1")), Some(ObjectRef("/users/{user}/orders/{order}/*", "7/9")))
    assertEquals(ObjectTemplate.read(Json.toJson("/a/{id}")), Some(ObjectTemplate("/a/{id}")))
    assertEquals(
      ObjectTemplate.read(Json.obj("path" -> "/a/{id}", "name" -> "a", "methods" -> Json.arr("get"), "budget" -> 10)),
      Some(ObjectTemplate("/a/{id}", "a", Seq("GET"), Some(10L)))
    )
    assertEquals(ObjectTemplate.read(Json.obj("name" -> "no path")), None)
  }

  test("without a template, what looks like an identifier names the object, and the rest of the path its kind") {
    assertEquals(ObjectPaths.auto(ObjectPaths.split("/users/42/orders/7")), Some(ObjectRef("/users/{id}/orders/{id}", "42/7")))
    assertEquals(
      ObjectPaths.auto(ObjectPaths.split("/docs/3f2b8c1e-9a4d-4e2f-8b1a-0c9d8e7f6a5b")).map(_.kind),
      Some("/docs/{id}")
    )
    assert(ObjectPaths.idLike("507f1f77bcf86cd799439011"), "an ObjectId")
    assert(ObjectPaths.idLike("01ARZ3NDEKTSV4RRFFQ69G5FAV"), "a ULID")
    assertEquals(Seq("v1", "orders", "me", "1.5", "", "1234567890123456789").filter(ObjectPaths.idLike), Seq.empty[String])
    assertEquals(ObjectPaths.auto(ObjectPaths.split("/api/v1/orders")), None)
    assertEquals(ObjectRef("k", "7/42").number, Some(42L))
    assertEquals(ObjectRef("k", "abc").number, None)
  }

  test("what the API contract says the object is comes after the declared templates, and before detection") {
    val fromContract = Some(ObjectRef("/accounts/{accountId}", "acc-7"))
    assertEquals(ObjectPaths.resolve(Seq.empty, true, "GET", "/accounts/acc-7", fromContract).map(_._1), fromContract)
    assertEquals(ObjectPaths.resolve(Seq(ObjectTemplate("/accounts/{id}", "account")), true, "GET", "/accounts/acc-7", fromContract).map(_._1), Some(ObjectRef("account", "acc-7")))
    assertEquals(ObjectPaths.resolve(Seq.empty, true, "GET", "/accounts/12", None).map(_._1), Some(ObjectRef("/accounts/{id}", "12")))
  }

  test("templates come first, detection after, and a preflight is never an object") {
    val templates = Seq(ObjectTemplate("/api/orders/{id}", name = "order"))
    assertEquals(ObjectPaths.resolve(templates, true, "GET", "/api/orders/abc").map(_._1), Some(ObjectRef("order", "abc")))
    assertEquals(ObjectPaths.resolve(templates, true, "GET", "/api/items/12").map(_._1), Some(ObjectRef("/api/items/{id}", "12")))
    assertEquals(ObjectPaths.resolve(templates, false, "GET", "/api/items/12"), None)
    assertEquals(ObjectPaths.resolve(templates, true, "OPTIONS", "/api/orders/12"), None)
  }

  test("an object read again is not new, and a dense run of new numbered ones is a walk") {
    val w     = new ObjectWatches()
    val first = w.touch("k", ObjectRef("o", "100"), 1000L, settings)
    assert(first.fresh)
    assert(!w.touch("k", ObjectRef("o", "100"), 1001L, settings).fresh)
    val walk  = (101 to 125).map(i => w.touch("k", ObjectRef("o", i.toString), 1000L + i, settings)).flatMap(_.sequential)
    assert(walk.nonEmpty, "twenty-six consecutive identifiers")
    assertEquals(walk.last.medianGap, 1L)
    assertEquals((walk.last.from, walk.last.to), (100L, 125L))
  }

  test("identifiers spread apart, or read too slowly, are not a walk") {
    val w = new ObjectWatches()
    val r = new scala.util.Random(7)
    assert((1 to 60).flatMap(i => w.touch("spread", ObjectRef("o", (r.nextInt(1000000) + 1).toString), i.toLong, settings).sequential).isEmpty)
    // one a minute: never twenty within ten minutes
    assert((1 to 60).flatMap(i => w.touch("slow", ObjectRef("o", i.toString), i * 60000L, settings).sequential).isEmpty)
  }

  test("object requests mostly refused or not found are an enumeration, and a few are not") {
    val w = new ObjectWatches()
    w.touch("k", ObjectRef("o", "1"), 1000L, settings)
    (1 to 9).foreach(_ => w.settle("k", denied = true, 1000L, settings))
    assertEquals(w.touch("k", ObjectRef("o", "2"), 1001L, settings).enumeration, None, "nine is under the minimum")
    w.settle("k", denied = true, 1002L, settings)
    assertEquals(w.touch("k", ObjectRef("o", "3"), 1003L, settings).enumeration, Some(Enumeration(10, 10)))
    (1 to 11).foreach(_ => w.settle("k", denied = false, 1004L, settings))
    assertEquals(w.touch("k", ObjectRef("o", "4"), 1005L, settings).enumeration, None, "under half refused")
    assertEquals(w.touch("k", ObjectRef("o", "5"), 1000L + 400000L, settings).enumeration, None, "a window later")
  }

  test("a new consumer is held to the warm-up ceiling, and then to its own pace") {
    val w     = new ObjectWatches()
    val bucket = 60000L
    val eager = (1 to 80).map(i => w.touch("eager", ObjectRef("o", s"x$i"), i.toLong, settings))
    assert(eager.take(50).forall(_.surge.isEmpty))
    assert(eager.drop(50).forall(_.surge.isDefined), "past the ceiling before any pace is learned")
    val calm  = (0 until 6).flatMap(b => (1 to 8).map(i => w.touch("calm", ObjectRef("o", s"$b-$i"), b * bucket + i, settings)))
    assert(calm.forall(_.surge.isEmpty))
    val burst = (1 to 60).map(i => w.touch("calm", ObjectRef("o", s"burst-$i"), 6 * bucket + i, settings))
    val first = burst.indexWhere(_.surge.isDefined) + 1
    assert(first > 10 && first <= 45, s"five times a pace of about eight, at request $first")
  }

  test("memory is bounded and idle consumers are swept") {
    val w = new ObjectWatches(maxKeys = 2)
    (1 to 4).foreach(i => w.touch(s"k$i", ObjectRef("o", "1"), 0L, settings))
    assertEquals(w.size, 2)
    assertEquals(w.sweep(7200000L, 3600000L), 2)
    assertEquals(w.size, 0)
  }

  test("a full table still sees a new consumer walk") {
    val w    = new ObjectWatches(maxKeys = 50)
    (1 to 2000).foreach(i => w.touch(s"k$i", ObjectRef("o", "1"), 0L, settings))
    val walk = (1 to 30).flatMap(i => w.touch("new", ObjectRef("o", i.toString), 1000L + i, settings).sequential)
    assert(walk.nonEmpty)
    assert(w.size <= 50, s"${w.size} keys")
  }

  test("a path says the same object however it is written") {
    val templates                 = Seq(ObjectTemplate("/orders/{id}", name = "order"))
    def declared(path: String)    = ObjectPaths.resolve(templates, false, "GET", path).map(_._1)
    def detected(path: String)    = ObjectPaths.resolve(Seq.empty, true, "GET", path).map(_._1)
    Seq(
      "/orders/42", "/orders/%34%32", "/orders/4%32", "/%6frders/42", "/orders/./42", "/orders/%2e/42", "/orders//42", "/orders/x/../42",
      "/orders/x/%2E%2e/42", "/orders/42/.", "/orders;v=1/42", "/orders/42;v=1", "/orders%2F42", "/orders%5c42", "/../orders/42?id=43"
    ).foreach { path =>
      assertEquals(declared(path), Some(ObjectRef("order", "42")), path)
      assertEquals(detected(path), Some(ObjectRef("/orders/{id}", "42")), path)
    }
    assertEquals(declared("/orders/a%2Fb"), Some(ObjectRef("order", "a/b")), "an identifier may have a slash of its own")
    assertEquals(declared("/orders/a+b%"), Some(ObjectRef("order", "a+b%")), "what is not encoded properly is left as it came")
    assertEquals(detected("/orders/00000000000000000000042").flatMap(_.number), Some(42L))
  }

  test("the consumers of one IPv6 /64 are one, and an IPv4 is itself") {
    def of(ip: String) = CloudApimObjectGuard.consumerOf(ClientIdentity(ip))
    assertEquals(of("2001:db8:1:2::1"), "ip:2001:db8:1:2::/64")
    assertEquals(of("2001:0db8:0001:0002:aaaa:bbbb:cccc:dddd"), of("2001:db8:1:2::1"))
    assertNotEquals(of("2001:db8:1:3::1"), of("2001:db8:1:2::1"))
    assertEquals(of("1.2.3.4"), "ip:1.2.3.4")
    assertEquals(of("::ffff:1.2.3.4"), "ip:::ffff:1.2.3.4")
    assertEquals(of("not:an:address"), "ip:not:an:address")
  }

  test("a budget counts distinct objects: reading again is free, a new one past it is refused and stays refused") {
    val budgets = new ObjectBudgets("objects", new InMemorySharedStateStore())
    def take(id: String, at: Long = 10000L) = await(budgets.take("k", id, 3L, 1.hour, at))
    assertEquals(take("a"), BudgetVerdict.Within(1L))
    assertEquals(take("b"), BudgetVerdict.Within(2L))
    assertEquals(take("a"), BudgetVerdict.Seen)
    assertEquals(take("c"), BudgetVerdict.Within(3L))
    assertEquals(take("d"), BudgetVerdict.Over(3L, 3600000L - 10000L))
    assertEquals(take("d"), BudgetVerdict.Over(3L, 3600000L - 10000L), "asking again is refused again")
    assertEquals(take("b"), BudgetVerdict.Seen, "what was read stays readable")
    assertEquals(await(budgets.take("other", "d", 3L, 1.hour, 10000L)), BudgetVerdict.Within(1L), "another consumer")
    assertEquals(take("d", 3600000L + 1L), BudgetVerdict.Within(1L), "the next window")
  }

  test("past the budget, an object asked several times at once is refused each time") {
    // each write waits a little, so that the requests overlap at every step
    val store   = new InMemorySharedStateStore() {
      private def late[A](f: => Future[A]): Future[A]                              = Future(scala.concurrent.blocking(Thread.sleep(20L))).flatMap(_ => f)
      override def incrBy(key: String, by: Long): Future[Long]                    = late(super.incrBy(key, by))
      override def sadd(key: String, member: String): Future[Boolean]             = super.sadd(key, member).flatMap(r => late(Future.successful(r)))
      override def sismember(key: String, member: String): Future[Boolean]        = super.sismember(key, member)
    }
    val budgets = new ObjectBudgets("objects", store)
    (1 to 3).foreach(i => await(budgets.take("k", s"o$i", 3L, 1.hour, 10L)))
    val first   = budgets.take("k", "o4", 3L, 1.hour, 11L)
    val others  = (1 to 8).map { _ => Thread.sleep(5L); budgets.take("k", "o4", 3L, 1.hour, 12L) }
    assertEquals(await(Future.sequence(first +: others)).filterNot(_.isInstanceOf[BudgetVerdict.Over]), Seq.empty[BudgetVerdict])
    assertEquals(await(budgets.take("k", "o1", 3L, 1.hour, 13L)), BudgetVerdict.Seen)
  }

  test("within the budget, an object asked several times at once is worth one") {
    val store   = new InMemorySharedStateStore()
    val budgets = new ObjectBudgets("objects", store)
    await(Future.sequence((1 to 20).map(_ => Future(budgets.take("k", "o1", 50L, 1.hour, 10L)).flatten)))
    assertEquals(await(budgets.take("k", "o2", 50L, 1.hour, 11L)), BudgetVerdict.Within(2L))
  }

  test("a budget seen over by another node is still refused here, and still free for what was read") {
    val store = new InMemorySharedStateStore()
    val one   = new ObjectBudgets("objects", store)
    val two   = new ObjectBudgets("objects", store)
    (1 to 2).foreach(i => await(one.take("k", s"o$i", 2L, 1.hour, 10L)))
    assert(await(two.take("k", "o3", 2L, 1.hour, 20L)).isInstanceOf[BudgetVerdict.Over])
    assertEquals(await(two.take("k", "o1", 2L, 1.hour, 30L)), BudgetVerdict.Seen)
  }

  test("a config survives a round trip, a bare path stays a string, and every field of the flow is described") {
    val cfg = CloudApimObjectGuardConfig(
      paths = Seq(ObjectTemplate("/a/{id}"), ObjectTemplate("/b/{id}", "b", Seq("GET"), Some(20L))),
      contribute = true,
      budget = 100L,
      budgetAction = "log",
      sequentialMaxGap = 2L
    )
    assertEquals(CloudApimObjectGuardConfig.format.reads(cfg.json).get, cfg)
    assertEquals((cfg.json \ "paths" \ 0).as[String], "/a/{id}")
    assertEquals(CloudApimObjectGuardConfig.format.reads(Json.obj()).get, CloudApimObjectGuardConfig.default)
    assertEquals(CloudApimObjectGuardConfig.configFlow.filterNot(CloudApimObjectGuardConfig.configSchema.keys.contains), Seq.empty[String])
  }
}
