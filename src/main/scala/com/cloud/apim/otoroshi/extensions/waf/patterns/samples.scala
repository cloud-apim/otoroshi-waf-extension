package com.cloud.apim.otoroshi.extensions.waf.patterns

/** An attack nobody suffered, to check an advisor with: a scan so plain that a model of any use says so. */
object PatternSamples {

  def scan(now: Long): PatternDetection = {
    val pattern = Pattern(
      Seq(
        PatternAttribute.Network   -> "AS64496",
        PatternAttribute.UserAgent -> "python-requests/2.31.0",
        PatternAttribute.Method    -> "GET",
        PatternAttribute.Path      -> "/wp-login.php"
      )
    )
    PatternDetection(
      id = "pattern_sample",
      routeId = "route_sample",
      routeName = "Sample route",
      pattern = pattern,
      networkName = Some("Example hosting"),
      firstSeen = now - 600000L,
      lastSeen = now,
      score = 100,
      reasons = Seq(
        PatternReason("surge", 45, "4800 requests of a kind this route had not seen in its history"),
        PatternReason("distributed", 25, "from about 640 sources, 7 requests each"),
        PatternReason("errors", 25, "99% refused or not found by the backend, usually 2% on this route", hostile = true)
      ),
      stats = PatternStats(
        requests = 4800L,
        expected = 0.0,
        routeRequests = 9100L,
        sources = 640L,
        targets = 1L,
        answered = 4800L,
        clientErrors = 4752L,
        refused = 0L,
        from = now - 600000L,
        to = now
      ),
      samples = Seq.empty,
      rule = None,
      noRule = Some("a sample has no rule"),
      settings = PatternSettings()
    )
  }
}
