package com.cloud.apim.otoroshi.extensions.waf.patterns

import play.api.libs.json.Json

/**
 * BEH-7 and BEH-8 without a gateway: what is counted, what is called an attack and what is not, and
 * the rule each one gets.
 */
class PatternDetectorSuite extends munit.FunSuite {

  private val chrome  = "Mozilla/5.0 Chrome/140"
  private val safari  = "Mozilla/5.0 Safari/26"
  private val android = "ShopApp/7.1 (Android)"
  private val script  = "python-requests/2.31.0"

  private def key(network: String, ua: String, method: String, path: String, tls: String = ""): PatternKey = PatternKey(tls, network, ua, method, path)

  private def sources(n: Int, prefix: String): Distinct = {
    val counter = new DistinctCounter()
    (1 to n).foreach(i => counter.add(s"$prefix-$i"))
    counter.snapshot
  }

  private def counts(n: Long, ips: Int, answered: Option[Long] = None, errors: Long = 0L, verified: Long = 0L, targets: Int = 1, from: String = "ip"): PatternCounts =
    PatternCounts(n, verified, answered.getOrElse(n), errors, 0L, sources(ips, from), sources(targets, "url"), Seq(s"$from-sample"))

  private def window(entries: (PatternKey, PatternCounts)*): RouteWindow =
    RouteWindow("route_1", "shop", 1L, 0L, 600000L, Json.obj(), Map.empty, entries.toMap)

  /** A shop on a usual ten minutes: browsers and an app from two access networks. */
  private val usual: Seq[(PatternKey, PatternCounts)] = Seq(
    key("AS3215", chrome, "GET", "/")                -> counts(900, 400, from = "home"),
    key("AS3215", safari, "GET", "/products/{id}")   -> counts(700, 300, targets = 200, from = "home"),
    key("AS12322", chrome, "GET", "/products/{id}")  -> counts(600, 250, targets = 180, from = "free"),
    key("AS12322", android, "GET", "/api/cart")      -> counts(500, 200, from = "free"),
    key("AS3215", chrome, "POST", "/login")          -> counts(60, 55, errors = 6, from = "home"),
    key("AS12322", android, "POST", "/login")        -> counts(40, 38, errors = 3, from = "free")
  )

  private def past(windows: Int = 200, entries: Seq[(PatternKey, PatternCounts)] = usual): RouteHistory =
    (1 to windows).foldLeft(RouteHistory.empty)((h, _) => h.learn(window(entries*), Seq.empty, 500))

  private val settings = DetectorSettings()

  // ---------------------------------------------------------------- counting

  test("distinct sources are exact in small numbers, close in large ones, and merge across nodes") {
    assertEquals(sources(20, "a").estimate, 20L)
    val large = sources(20000, "a").estimate
    assert(large > 12000L && large < 30000L, s"$large for 20000")
    assertEquals(sources(15, "a").merge(sources(15, "a")).estimate, 15L, "the same ones on two nodes")
    assertEquals(Distinct.decode(sources(500, "a").encoded), sources(500, "a"))
    assertEquals(Distinct.source("2001:db8:1:2::1"), Distinct.source("2001:db8:1:2:ffff::9"), "one /64 is one source")
    assertNotEquals(Distinct.source("2001:db8:1:2::1"), Distinct.source("2001:db8:1:3::1"))
    assertEquals(Distinct.source("203.0.113.7"), "203.0.113.7")
  }

  test("identifiers are folded, and a client cannot send the marker of what is no longer known") {
    val k = PatternKeys.of("get", "/orders/1234/items/3fa85f64-5717-4562-b3fc-2c963f66afa6", Some("*"), Some("AS1"), None, tlsExpected = false)
    assertEquals(k.path, "/orders/{id}/items/{id}")
    assertEquals(k.method, "GET")
    assert(k.usable(PatternAttribute.UserAgent) && k.userAgent != PatternKey.Other)
    assertEquals(k.tls, PatternKey.Unknown, "no header is configured: nothing to say about the fingerprint")
    assertEquals(PatternKeys.of("GET", "/", None, None, None, tlsExpected = true).tls, PatternKey.None, "configured and missing is a value")
    assertEquals(PatternKeys.of("GET", "/", None, None, None, tlsExpected = false).userAgent, PatternKey.None)
  }

  test("a flood of random paths and clients is counted whole, in bounded memory") {
    val collector = new PatternCollector(600000L, CollectorLimits(maxKeysPerRoute = 200, maxPathsPerRoute = 50, maxPublishedKeys = 100))
    (1 to 20000).foreach { i =>
      val k = PatternKeys.of("GET", s"/x${i}y/page", Some(s"agent-$i"), Some(s"AS${i % 5000}"), None, tlsExpected = false)
      collector.observe("route_1", "shop", Json.obj(), k, None, s"10.0.${i % 250}.${i % 200}", s"/x$i", verifiedBot = false, now = 1000L).answer(404)
    }
    val drained = collector.drain(2000L)
    assertEquals(drained.size, 1)
    assertEquals(drained.head.requests, 20000L, "nothing is lost")
    assertEquals(drained.head.clientErrors, 20000L)
    assert(drained.head.counts.size <= 101, s"${drained.head.counts.size} keys published")
  }

  test("a window that closes is published once more, then forgotten") {
    val collector = new PatternCollector(1000L, CollectorLimits())
    val cell      = collector.observe("r", "r", Json.obj(), key("AS1", "a", "GET", "/"), None, "10.0.0.1", "/", verifiedBot = false, now = 900L)
    assertEquals(collector.drain(950L).head.answered, 0L)
    cell.answer(200)
    assertEquals(collector.drain(960L).size, 0, "an answer alone does not publish")
    assertEquals(collector.drain(1100L).head.answered, 1L, "but the closed window carries it")
    assertEquals(collector.drain(1200L).size, 0)
    collector.drain(2100L)
    assertEquals(collector.size, 0)
  }

  test("windows and histories survive the shared state") {
    val w = window(usual*).copy(networks = Map("AS3215" -> "Orange"))
    assertEquals(RouteWindow.read(Json.parse(Json.stringify(w.json))), Some(w))
    val h = past(3)
    assertEquals(RouteHistory.read(Json.parse(Json.stringify(h.json))), h)
  }

  // ---------------------------------------------------------------- what is not an attack

  test("a usual window, a busy one and a quiet one find nothing") {
    assertEquals(PatternDetector.analyse(window(usual*), past(), settings), Seq.empty)
    val double = usual.map { case (k, c) => k -> c.copy(requests = c.requests * 2, answered = c.answered * 2) }
    assertEquals(PatternDetector.analyse(window(double*), past(), settings), Seq.empty)
  }

  test("nothing is said before the route has been learned") {
    val attack = window((usual :+ (key("AS14061", script, "POST", "/login") -> counts(5000, 500, errors = 4900)))*)
    assertEquals(PatternDetector.analyse(attack, past(100), settings), Seq.empty)
    assertEquals(PatternDetector.analyse(attack, past(200), settings).size, 1)
  }

  test("a new version of an app replacing the old one is not an attack") {
    val renewed = usual.map {
      case (k, c) if k.userAgent == android => k.copy(userAgent = "ShopApp/7.2 (Android)") -> c
      case other                            => other
    }
    assertEquals(PatternDetector.analyse(window(renewed*), past(), settings), Seq.empty)
  }

  test("a crowd on one page, from everywhere and served, is not an attack") {
    val crowd = usual ++ Seq("AS3215", "AS12322", "AS5410", "AS15557").flatMap(n =>
      Seq(chrome, safari, android).map(ua => key(n, ua, "GET", "/sale") -> counts(900, 700, from = s"$n-$ua"))
    )
    val found = PatternDetector.analyse(window(crowd*), past(), settings)
    assertEquals(found, Seq.empty, found.map(f => f.pattern.label -> f.score))
  }

  test("a verified crawler that comes in force is neither an attack nor hidden by a rule") {
    val crawl = usual :+ (key("AS15169", "Googlebot/2.1", "GET", "/products/{id}") -> counts(6000, 120, verified = 6000, targets = 4000, from = "google"))
    assertEquals(PatternDetector.analyse(window(crawl*), past(), settings), Seq.empty)
  }

  test("a handful of addresses is not a pattern") {
    val one = usual :+ (key("AS14061", script, "POST", "/login") -> counts(5000, 4, errors = 4900, from = "bad"))
    assertEquals(PatternDetector.analyse(window(one*), past(), settings), Seq.empty)
    val rotating = usual ++ (1 to 100).map(i => key("AS14061", s"agent/$i", "POST", "/login") -> counts(50, 1, errors = 50, from = "bad"))
    assertEquals(PatternDetector.analyse(window(rotating*), past(), settings), Seq.empty, "one address, a hundred User-Agents")
  }

  // ---------------------------------------------------------------- what is

  test("credential stuffing from a thousand addresses is one finding, with a rule that says all it shares") {
    val attack = usual :+ (key("AS14061", script, "POST", "/login") -> counts(4000, 1000, errors = 3950, from = "bad"))
    val found  = PatternDetector.analyse(window(attack*), past(), settings)
    assertEquals(found.size, 1)
    val f      = found.head
    assertEquals(f.pattern.values.map(_._2), Seq("AS14061", script, "POST", "/login"))
    assert(f.score >= 80 && f.hostile, s"${f.score}: ${f.reasons}")
    val rule   = f.rule.toOption.get
    assertEquals(rule.pattern, f.pattern)
    assertEquals(rule.past.collateral, 0.0)
    assert(rule.coverage > 0.99)
    assertEquals(f.samples, Seq("bad-sample"), "the examples are the attacker's, not whoever was signing in")
    usual.foreach { case (k, _) => assertEquals(rule.pattern.matches(k), PatternMatch.No) }
  }

  test("an attack that takes a browser's User-Agent from access networks is told by what is left") {
    val networks = (1 to 40).map(i => s"AS${60000 + i}")
    val attack   = usual ++ networks.map(n => key(n, "okhttp/4.9", "POST", "/login") -> counts(100, 40, errors = 98, from = n))
    val found    = PatternDetector.analyse(window(attack*), past(), settings)
    assertEquals(found.size, 1)
    assertEquals(found.head.pattern.values.map(_._2), Seq("okhttp/4.9", "POST", "/login"), "no network: the attack has none in common")
    assert(found.head.rule.isRight)
  }

  test("a fingerprint tells an attack that copies a browser from the browsers") {
    val real   = usual.map { case (k, c) => k.copy(tls = "t13d1516h2_aaa") -> c }
    val attack = real ++ (1 to 30).map(i => key(s"AS${60000 + i}", chrome, "POST", "/login", tls = "t13i1910h1_bbb") -> counts(120, 60, errors = 118, from = s"n$i"))
    val found  = PatternDetector.analyse(window(attack*), past(entries = real), settings)
    assertEquals(found.map(_.pattern.values.map(_._2)), Seq(Seq("t13i1910h1_bbb", chrome, "POST", "/login")))
    assert(found.head.rule.isRight)
  }

  test("an attack with nothing of its own is reported and gets no rule") {
    val uas    = (1 to 60).map(i => s"agent/$i")
    val attack = usual ++ uas.zipWithIndex.map { case (ua, i) => key(s"AS${61000 + i}", ua, "POST", "/login") -> counts(80, 60, errors = 79, from = ua) }
    val found  = PatternDetector.analyse(window(attack*), past(), settings)
    assertEquals(found.size, 1)
    assertEquals(found.head.pattern.values.map(_._2), Seq("POST", "/login"))
    assert(found.head.rule.left.toOption.exists(_.contains("too little in common")), found.head.rule)
  }

  test("a rule that would have touched usual traffic is refused, and says so") {
    // the attacker is exactly the app, from the app's own network
    val attack = usual.map {
      case (k, _) if k == key("AS12322", android, "POST", "/login") => k -> counts(4000, 900, errors = 3900, from = "bad")
      case other                                                    => other
    }
    val found  = PatternDetector.analyse(window(attack*), past(), settings)
    assertEquals(found.size, 1)
    assert(found.head.rule.left.toOption.exists(_.contains("past traffic")), found.head.rule)
  }

  test("a rule that a verified bot matches too is refused") {
    val shared = key("AS15169", "Agent/1", "GET", "/products/{id}")
    val attack = usual :+ (shared -> counts(6000, 400, answered = Some(1000), verified = 10, from = "bad"))
    val found  = PatternDetector.analyse(window(attack*), past(), settings)
    assert(found.head.rule.left.toOption.exists(_.contains("verified bot")), found.head.rule)
  }

  test("two attacks at once are two findings") {
    val attack = usual ++ Seq(
      key("AS14061", script, "POST", "/login")      -> counts(4000, 1000, errors = 3950, from = "bad"),
      key("AS9009", "curl/8", "GET", "/wp-login.php") -> counts(2500, 300, errors = 2500, from = "scan")
    )
    val found  = PatternDetector.analyse(window(attack*), past(), settings)
    assertEquals(found.map(_.pattern.values.map(_._2).last).toSet, Set("/login", "/wp-login.php"))
  }

  test("what lost its detail counts against a rule") {
    val blurred = usual :+ (key("AS14061", PatternKey.Other, "POST", "/login") -> counts(30, 10))
    val replay  = past(entries = blurred).replay(Pattern(Seq(PatternAttribute.Network -> "AS14061", PatternAttribute.UserAgent -> script)))
    assertEquals(replay.touched, 0L)
    assertEquals(replay.uncertain, 30L * 200)
    assert(replay.collateral > 0.0)
  }

  test("an attack is not learned as usual traffic") {
    val attack  = key("AS14061", script, "POST", "/login")
    val pattern = Pattern(Seq(PatternAttribute.Network -> "AS14061", PatternAttribute.UserAgent -> script))
    val h       = past().learn(window((usual :+ (attack -> counts(4000, 1000)))*), Seq(pattern), 500)
    assertEquals(h.counts.get(attack), None)
    assertEquals(h.windows, 201)
  }

  test("a large route is analysed in well under a second") {
    val random = new scala.util.Random(7)
    def keys(n: Int) = (1 to n).map(_ => key(s"AS${random.nextInt(60)}", s"ua-${random.nextInt(40)}", if (random.nextBoolean()) "GET" else "POST", s"/p${random.nextInt(80)}"))
    val h      = RouteHistory(1000, 1000000L, 2000L, 1000000L, 100L, keys(4000).map(_ -> PastCounts(250L, 5L, 0L)).toMap)
    val w      = window(keys(300).map(_ -> counts(2000, 400))*)
    PatternDetector.analyse(w, h, settings)
    val from   = System.nanoTime()
    PatternDetector.analyse(w, h.copy(windows = 1001), settings)
    val took   = (System.nanoTime() - from) / 1000000L
    assert(took < 1000L, s"$took ms")
  }
}
