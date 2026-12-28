package com.cloud.apim.otoroshi.extensions.waf.security

import play.api.Logger

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future, Promise}

/** What a node decided and could not write, or had not written yet when the shared state was read. */
class BanSharingSuite extends munit.FunSuite {

  private given ExecutionContext = ExecutionContext.global
  private def await[A](f: Future[A]): A = Await.result(f, 5.seconds)

  /** A shared state that can refuse what is written to it, or answer a reading later than it was made. */
  private class Shared extends InMemorySharedStateStore {
    @volatile var refusing: Boolean             = false
    @volatile var reading: Option[Promise[Unit]] = None
    val written: AtomicInteger                  = new AtomicInteger(0)

    private def write(f: => Future[Unit]): Future[Unit] =
      if (refusing) Future.failed(new RuntimeException("the shared state is read only")) else { written.incrementAndGet(); f }

    override def hset(key: String, field: String, value: String): Future[Unit] = write(super.hset(key, field, value))
    override def hdel(key: String, fields: Seq[String]): Future[Unit]          = write(super.hdel(key, fields))
    override def del(key: String): Future[Unit]                                = write(super.del(key))
    override def hgetall(key: String): Future[Map[String, String]] = {
      val seen = super.hgetall(key)
      reading.fold(seen)(_.future.flatMap(_ => seen))
    }
  }

  private def node(shared: SharedStateStore, name: String = "a") = new BanStore("bans", shared, name, Logger("test"))

  private def allowlist(shared: SharedStateStore) = new AllowlistStore("allow", shared, Logger("test"))

  private val ref   = IdentityRef("ip", "1.2.3.4")
  private val other = IdentityRef("ip", "5.6.7.8")

  test("a ban that could not be shared outlives the refreshes, and is written again until it is") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    shared.refusing = true
    assert(await(a.ban(ref, 1.hour, "test")).issued)
    assertEquals(await(a.refresh()), 1)
    assertEquals(await(a.refresh()), 1)
    assert(a.check(ref).isDefined, "it stays on the node that gave it")
    shared.refusing = false
    await(a.refresh())
    await(b.refresh())
    assertEquals(b.check(ref).map(_.issuedBy), Some("a"), "and the others get it once the shared state takes it")
  }

  test("a ban given while a refresh reads the shared state is not dropped by it") {
    val shared  = new Shared
    val a       = node(shared)
    val answer  = Promise[Unit]()
    shared.reading = Some(answer)
    val refresh = a.refresh()
    await(a.ban(ref, 1.hour, "test"))
    answer.success(())
    await(refresh)
    assert(a.check(ref).isDefined)
  }

  test("an unban given while a refresh reads the shared state is not undone by it") {
    val shared  = new Shared
    val a       = node(shared)
    await(a.ban(ref, 1.hour, "test"))
    await(a.refresh())
    val answer  = Promise[Unit]()
    shared.reading = Some(answer)
    val refresh = a.refresh()
    await(a.unban(ref))
    answer.success(())
    await(refresh)
    assertEquals(a.check(ref), None)
  }

  test("an unban that could not be shared stays one, and is written again") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    await(a.ban(ref, 1.hour, "test"))
    await(a.refresh())
    shared.refusing = true
    assertEquals(await(a.unban(ref)), false, "the caller is told it did not get there")
    await(a.refresh())
    assertEquals(a.check(ref), None)
    shared.refusing = false
    await(a.refresh())
    await(b.refresh())
    assertEquals(b.check(ref), None)
  }

  test("lifting every ban holds too when it could not be shared") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    await(a.ban(ref, 1.hour, "test"))
    await(a.ban(other, 1.hour, "test"))
    await(a.refresh())
    shared.refusing = true
    await(a.unbanAll())
    assertEquals(await(a.refresh()), 0)
    shared.refusing = false
    await(a.refresh())
    assertEquals(await(b.refresh()), 0)
  }

  test("a ban that ended before it could be shared is forgotten, not written") {
    val shared = new Shared
    val a      = node(shared)
    shared.refusing = true
    await(a.ban(ref, 20.millis, "test"))
    Thread.sleep(40L)
    shared.refusing = false
    assertEquals(await(a.refresh()), 0)
    assertEquals(shared.written.get(), 0)
    assertEquals(await(shared.hgetall("bans")), Map.empty[String, String])
  }

  test("a ban of another node goes away when it is lifted there") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    await(b.ban(ref, 1.hour, "test"))
    await(a.refresh())
    assert(a.check(ref).isDefined)
    await(b.unban(ref))
    await(a.refresh())
    assertEquals(a.check(ref), None)
  }

  test("and an extension that could not be shared does not bring it back") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    await(b.ban(ref, 1.hour, "test"))
    await(a.refresh())
    shared.refusing = true
    assert(await(a.extend(ref, 1.hour, "ops@example.com")).isDefined)
    shared.refusing = false
    await(b.unban(ref))
    await(a.refresh())
    assertEquals(a.check(ref), None)
    assertEquals(await(b.refresh()), 0)
  }

  test("an extension that could not be shared is written again") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    await(a.ban(ref, 1.hour, "test"))
    await(a.refresh())
    shared.refusing = true
    val until  = await(a.extend(ref, 1.hour, "ops@example.com")).get.until
    await(a.refresh())
    assertEquals(a.check(ref).map(_.until), Some(until))
    shared.refusing = false
    await(a.refresh())
    await(b.refresh())
    assertEquals(b.check(ref).map(_.until), Some(until))
  }

  test("an unban that waits does not lift the ban another node gave since") {
    val shared = new Shared
    val (a, b) = (node(shared), node(shared, "b"))
    await(a.ban(ref, 1.hour, "first"))
    await(a.refresh())
    shared.refusing = true
    await(a.unban(ref))
    shared.refusing = false
    Thread.sleep(5L)
    await(b.ban(ref, 1.hour, "again"))
    await(a.refresh())
    assertEquals(a.check(ref).map(_.reason), Some("again"))
    await(b.refresh())
    assertEquals(b.check(ref).map(_.reason), Some("again"))
  }

  test("what waits is bounded, and what is past the limit is given all the same") {
    val shared = new Shared
    val a      = new BanStore("bans", shared, "a", Logger("test"), maxPending = 1)
    shared.refusing = true
    await(a.ban(ref, 1.hour, "test"))
    await(a.ban(other, 1.hour, "test"))
    assert(a.check(other).isDefined)
    assertEquals(await(a.refresh()), 1)
    assert(a.check(ref).isDefined)
  }

  test("a caller whose address is there in two spellings is one caller, banned and lifted once") {
    val shared = new Shared
    val a      = node(shared)
    val (long, short) = (IdentityRef("ip", "2001:db8:0:0:0:0:0:1"), IdentityRef("ip", "2001:db8::1"))
    Seq(long, short).foreach { spelling =>
      val now = System.currentTimeMillis()
      await(shared.hset("bans", spelling.key, play.api.libs.json.Json.stringify(BanEntry(spelling, "test", Seq.empty, 0, now, now + 60000L, "b").json)))
    }
    assertEquals(await(a.refresh()), 1)
    assert(a.check(long).isDefined && a.check(short).isDefined)
    assert(await(a.unban(short)))
    assertEquals(await(shared.hgetall("bans")), Map.empty[String, String])
    assertEquals(await(a.refresh()), 0)
  }

  test("an allowlist entry that could not be shared outlives the refreshes, and is written again until it is") {
    val shared = new Shared
    val (a, b) = (allowlist(shared), allowlist(shared))
    val bans   = new BanStore("bans", shared, "a", Logger("test"), a.check(_: IdentityRef))
    shared.refusing = true
    await(a.allow(ref, "partner", "ops@example.com"))
    assertEquals(await(a.refresh()), 1)
    assertEquals(await(a.refresh()), 1)
    assert(!await(bans.ban(ref, 1.hour, "test")).issued, "it still cannot be banned")
    shared.refusing = false
    await(a.refresh())
    await(b.refresh())
    assertEquals(b.check(ref).map(_.reason), Some("partner"), "and the others get it once the shared state takes it")
  }

  test("an allowlist entry given while a refresh reads the shared state is not dropped by it") {
    val shared  = new Shared
    val a       = allowlist(shared)
    val answer  = Promise[Unit]()
    shared.reading = Some(answer)
    val refresh = a.refresh()
    await(a.allow(ref, "partner", "ops@example.com"))
    answer.success(())
    await(refresh)
    assert(a.check(ref).isDefined)
  }

  test("an allowlist entry whose removal could not be shared stays removed, and it is written again") {
    val shared = new Shared
    val (a, b) = (allowlist(shared), allowlist(shared))
    await(a.allow(ref, "partner", "ops@example.com"))
    await(a.refresh())
    shared.refusing = true
    assertEquals(await(a.remove(ref)), false, "the caller is told it did not get there")
    await(a.refresh())
    assertEquals(a.check(ref), None)
    shared.refusing = false
    await(a.refresh())
    await(b.refresh())
    assertEquals(b.check(ref), None)
  }

  test("a removal that waits does not take away the entry another node gave since") {
    val shared = new Shared
    val (a, b) = (allowlist(shared), allowlist(shared))
    await(a.allow(ref, "first", "ops@example.com"))
    await(a.refresh())
    shared.refusing = true
    await(a.remove(ref))
    shared.refusing = false
    Thread.sleep(5L)
    await(b.allow(ref, "again", "ops@example.com"))
    await(a.refresh())
    assertEquals(a.check(ref).map(_.reason), Some("again"))
    await(b.refresh())
    assertEquals(b.check(ref).map(_.reason), Some("again"))
  }

  test("an allowlist entry that ended before it could be shared is forgotten, not written") {
    val shared = new Shared
    val a      = allowlist(shared)
    shared.refusing = true
    await(a.allow(ref, "while we tune", "ops@example.com", Some(System.currentTimeMillis() + 20L)))
    Thread.sleep(40L)
    shared.refusing = false
    assertEquals(await(a.refresh()), 0)
    assertEquals(shared.written.get(), 0)
  }

  test("a store that throws instead of failing changes nothing to it") {
    val shared = new Shared {
      override def hset(key: String, field: String, value: String): Future[Unit] =
        if (refusing) throw new RuntimeException("could not connect") else super.hset(key, field, value)
    }
    val a      = node(shared)
    shared.refusing = true
    assert(await(a.ban(ref, 1.hour, "test")).issued)
    await(a.refresh())
    assert(a.check(ref).isDefined)
    val allowed = allowlist(shared)
    assertEquals(await(allowed.allow(other, "partner", "ops@example.com")).ref, other)
    await(allowed.refresh())
    assert(allowed.check(other).isDefined)
  }
}
