package com.cloud.apim.otoroshi.extensions.waf.bots

import com.cloud.apim.otoroshi.extensions.waf.entities.{BotPolicy, BotRule, CanaryToken, HoneypotPolicy}
import play.api.Logger

import java.io.ByteArrayOutputStream
import java.net.{DatagramPacket, DatagramSocket, InetAddress}
import scala.concurrent.duration.DurationInt

class BotCatalogSuite extends munit.FunSuite {

  test("user agents match case-insensitively, on a substring") {
    val googlebot = BotCatalog.all.find(_.name == "googlebot").get
    assert(googlebot.matches("Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"))
    assert(googlebot.matches("GOOGLEBOT"))
    assert(!googlebot.matches("Mozilla/5.0 (Macintosh) Safari/605"))
  }

  test("catalog names are unique") {
    val names = BotCatalog.all.map(_.name)
    assertEquals(names.distinct.size, names.size)
  }

  test("every search crawler is verifiable — that is the point of listing it") {
    BotCatalog.searchBots.foreach(sig => assert(sig.verifiable, s"${sig.name} has no rdns suffix to check"))
  }

  test("ai crawlers are mostly unverifiable, which is itself the finding") {
    val verifiable = BotCatalog.aiBots.count(_.verifiable)
    assertEquals(verifiable, 0, "none of them publish a verification method, so a policy on them rests on a self-declared string")
  }

  test("every signature carries at least one user agent fragment") {
    BotCatalog.all.foreach(sig => assert(sig.uaContains.exists(_.trim.nonEmpty), s"${sig.name} matches nothing"))
  }

  test("the ai category covers the crawlers people actually ask about") {
    val names = BotCatalog.aiBots.map(_.name).toSet
    Seq("gptbot", "claudebot", "ccbot", "perplexitybot", "bytespider").foreach { n =>
      assert(names.contains(n), s"$n is missing from the catalog")
    }
  }
}

class BotPolicySuite extends munit.FunSuite {

  private val policy = BotPolicy(id = "p", name = "p")

  test("a name rule beats a category rule") {
    val custom = policy.copy(rules = Seq(BotRule("category:ai", "monitor", 10), BotRule("name:gptbot", "deny", 0)))
    val gptbot = BotCatalog.all.find(_.name == "gptbot").get
    val ccbot  = BotCatalog.all.find(_.name == "ccbot").get
    assertEquals(custom.ruleFor(gptbot).action, "deny")
    assertEquals(custom.ruleFor(ccbot).action, "monitor")
  }

  test("an unmatched signature falls back to monitoring, never to denying") {
    val bare = policy.copy(rules = Seq.empty)
    assertEquals(bare.ruleFor(BotCatalog.all.head).action, "monitor")
  }

  test("the shipped defaults deny nothing") {
    BotCatalog.all.foreach { sig =>
      assertNotEquals(policy.ruleFor(sig).action, "deny", s"${sig.name} would be denied on install")
    }
  }

  test("challenge is not a bot rule action — there is one challenge implementation") {
    assertEquals(BotRule.actions, Seq("allow", "monitor", "deny"))
  }

  test("robots.txt is generated from the rules, so the file cannot drift from what is enforced") {
    val custom = policy.copy(rules = Seq(BotRule("category:ai", "deny", 0), BotRule("category:search", "allow", 0)))
    val txt    = custom.robotsTxt
    assert(txt.contains("User-agent: gptbot"), txt)
    assert(txt.contains("Disallow: /"))
    assert(!txt.contains("User-agent: googlebot"), "an allowed crawler must not be disallowed in the file")
    assert(txt.contains("enforced at the gateway"))
  }

  test("nothing is disallowed when nothing is denied") {
    assert(!policy.robotsTxt.contains("Disallow: /"))
  }

  test("extra robots directives are appended") {
    assert(policy.copy(robotsExtra = "Sitemap: https://x/sitemap.xml").robotsTxt.contains("Sitemap:"))
  }

  test("the entity round-trips with its catalog") {
    val back = BotPolicy.format.reads(BotPolicy.format.writes(policy)).get
    assertEquals(back.signatures.size, BotCatalog.all.size)
    assertEquals(back.rules, BotRule.defaults)
  }
}

class HoneypotPolicySuite extends munit.FunSuite {

  private val policy = HoneypotPolicy(id = "h", name = "h")

  test("exact paths match, and nothing else does") {
    assertEquals(policy.matchingPath("/.env"), Some("/.env"))
    assertEquals(policy.matchingPath("/.ENV"), Some("/.env"), "matching is case-insensitive")
    assertEquals(policy.matchingPath("/api/users"), None)
    assertEquals(policy.matchingPath("/.environment"), None, "an exact pattern must not match a longer path")
  }

  test("a trailing star is a prefix match") {
    assertEquals(policy.matchingPath("/wp-admin/install.php"), Some("/wp-admin*"))
    assertEquals(policy.matchingPath("/phpmyadmin/index.php"), Some("/phpmyadmin*"))
  }

  test("the shipped paths are things no client of yours ever requests") {
    assert(HoneypotPolicy.defaultPaths.contains("/.env"))
    assert(HoneypotPolicy.defaultPaths.contains("/wp-login.php"))
    assert(HoneypotPolicy.defaultPaths.contains("/.git/config"))
    assert(HoneypotPolicy.defaultPaths.forall(_.startsWith("/")))
  }

  test("it answers 404 by default — a 403 would confirm something is there") {
    assertEquals(policy.status, 404)
    assert(policy.denies)
    assert(!policy.bans, "banning on the first hit is opt-in")
  }

  test("canaries are found wherever they were told to look") {
    val anywhere = CanaryToken("CANARY-123", "planted apikey")
    assert(anywhere.presentIn("/x?k=CANARY-123", "/x", "k=CANARY-123", Seq.empty))
    assert(anywhere.presentIn("/x", "/x", "", Seq("Bearer CANARY-123")))
    assert(!anywhere.presentIn("/x", "/x", "", Seq("Bearer something-else")))

    val headerOnly = CanaryToken("CANARY-123", where = "header")
    assert(headerOnly.presentIn("/x?k=CANARY-123", "/x", "k=CANARY-123", Seq.empty) == false, "query is not header")
    assert(headerOnly.presentIn("/x", "/x", "", Seq("CANARY-123")))

    val queryOnly = CanaryToken("CANARY-123", where = "query")
    assert(queryOnly.presentIn("/x?k=CANARY-123", "/x", "k=CANARY-123", Seq.empty))
    assert(!queryOnly.presentIn("/x", "/x", "", Seq("CANARY-123")))
  }

  test("an empty canary never matches anything") {
    assert(!CanaryToken("").presentIn("/anything", "/anything", "everything", Seq("everything")))
    assert(!CanaryToken("   ").presentIn("/x", "/x", "", Seq.empty))
  }

  test("the entity round-trips") {
    val p    = policy.copy(canaries = Seq(CanaryToken("v", "d", "query")), action = "ban")
    val back = HoneypotPolicy.format.reads(HoneypotPolicy.format.writes(p)).get
    assertEquals(back, p)
    assert(back.bans)
  }
}

/** Whether a crawler is what it says, against a name server that answers, denies, fails or keeps quiet. */
class BotVerifierSuite extends munit.FunSuite {

  private val googlebot = BotCatalog.all.find(_.name == "googlebot").get
  private val crawler   = "66.249.66.1"
  private val ptr       = "1.66.249.66.in-addr.arpa"

  private sealed trait Answer
  private case class Records(values: String*) extends Answer
  private case class Code(value: Int)         extends Answer
  private case object Silence                 extends Answer

  /** A name server over UDP, asked by the resolver the extension uses. A name it does not know does not exist. */
  private final class NameServer(zone: Map[(String, String), Answer]) {
    private val socket = new DatagramSocket(0, InetAddress.getLoopbackAddress)
    private val thread = new Thread(() => {
      while (!socket.isClosed) {
        try {
          val packet = new DatagramPacket(new Array[Byte](512), 512)
          socket.receive(packet)
          val query  = packet.getData.take(packet.getLength)
          var labels = Seq.empty[String]
          var at     = 12
          while (query(at) != 0) { labels = labels :+ new String(query, at + 1, query(at).toInt); at += query(at) + 1 }
          val kind   = query(at + 2).toInt match { case 1 => "A"; case 12 => "PTR"; case 28 => "AAAA"; case o => o.toString }
          val out    = new ByteArrayOutputStream()
          def reply(code: Int, values: Seq[String]): Unit = {
            out.write(query, 0, 2)
            out.write(Array[Byte](0x81.toByte, (0x80 | code).toByte, 0, 1, 0, values.size.toByte, 0, 0, 0, 0))
            out.write(query, 12, at + 5 - 12)
            values.foreach { value =>
              val data = if (kind == "PTR") value.split('.').flatMap(l => l.length.toByte +: l.getBytes) :+ 0.toByte else InetAddress.getByName(value).getAddress
              out.write(Array[Byte](0xc0.toByte, 12) ++ query.slice(at + 1, at + 5) ++ Array[Byte](0, 0, 0, 60, 0, data.length.toByte) ++ data)
            }
            socket.send(new DatagramPacket(out.toByteArray, out.size, packet.getSocketAddress))
          }
          zone.getOrElse((labels.mkString("."), kind), Code(3)) match {
            case Records(values*) => reply(0, values)
            case Code(value)      => reply(value, Seq.empty)
            case Silence          => ()
          }
        } catch { case _: Throwable => () }
      }
    })
    thread.setDaemon(true)
    thread.start()
    def url: String  = s"dns://127.0.0.1:${socket.getLocalPort}"
    def stop(): Unit = socket.close()
  }

  private def verdict(zone: ((String, String), Answer)*)(ip: String): BotVerdict = {
    val server   = new NameServer(zone.toMap)
    val settings = BotVerificationSettings(timeout = 200.millis)
    val verifier = new BotVerifier(() => settings, Logger("bot-suite"), server.url)
    try {
      assertEquals(verifier.check(ip, googlebot), BotVerdict.Unknown, "the first request does not wait")
      val deadline = System.currentTimeMillis() + 10000L
      while (verifier.cached == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
      assertEquals(verifier.cached, 1, "the lookup did not end")
      verifier.check(ip, googlebot)
    } finally server.stop()
  }

  private val name  = "crawl-66-249-66-1.googlebot.com"
  private val named = (ptr, "PTR") -> Records(name)

  test("a crawler whose name comes back to its address is verified") {
    assertEquals(verdict(named, (name, "A") -> Records(crawler))(crawler), BotVerdict.Verified)
    val v6 = "2001:4860:4801:10::1"
    val r6 = "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.1.0.0.1.0.8.4.0.6.8.4.1.0.0.2.ip6.arpa"
    assertEquals(verdict((r6, "PTR") -> Records(name), (name, "AAAA") -> Records(v6))(v6), BotVerdict.Verified)
  }

  test("no name, the name of someone else, or a name that does not come back, is an impersonator") {
    assertEquals(verdict()(crawler), BotVerdict.Impersonator, "there is no such name")
    assertEquals(verdict((ptr, "PTR") -> Records())(crawler), BotVerdict.Impersonator, "the name has no such record")
    assertEquals(verdict((ptr, "PTR") -> Records("vps-1.example.com"))(crawler), BotVerdict.Impersonator)
    assertEquals(verdict(named, (name, "A") -> Records("192.0.2.1"))(crawler), BotVerdict.Impersonator)
    assertEquals(verdict(named)(crawler), BotVerdict.Impersonator, "a name anyone can put on their own address")
  }

  test("a name server that fails or keeps quiet accuses nobody") {
    assertEquals(verdict((ptr, "PTR") -> Code(2))(crawler), BotVerdict.Unknown)
    assertEquals(verdict((ptr, "PTR") -> Code(5))(crawler), BotVerdict.Unknown)
    assertEquals(verdict((ptr, "PTR") -> Silence)(crawler), BotVerdict.Unknown)
    assertEquals(verdict(named, (name, "A") -> Code(2))(crawler), BotVerdict.Unknown)
    assertEquals(verdict(named, (name, "A") -> Silence)(crawler), BotVerdict.Unknown)
  }

  test("a name that is not one is never looked up") {
    // a lookup of a url would leave the DNS for the protocol of the url
    val url = "ldap://127.0.0.1/a.googlebot.com"
    assertEquals(verdict((ptr, "PTR") -> Records(url))(crawler), BotVerdict.Impersonator)
    assertEquals(verdict()("not-an-address"), BotVerdict.Unknown)
  }
}
