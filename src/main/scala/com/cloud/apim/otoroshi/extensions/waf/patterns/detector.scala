package com.cloud.apim.otoroshi.extensions.waf.patterns

import play.api.libs.json.*

/** What it takes to call something an attack, and to propose a rule against it (BEH-7, BEH-8). */
final case class DetectorSettings(
    minRequests: Long = 300L,
    minSources: Long = 10L,
    surgeFactor: Double = 5.0,
    minScore: Int = 65,
    minCoverage: Double = 0.8,
    maxCollateral: Double = 0.001,
    learningWindows: Int = 144
)

/** One reason behind a score, in words. `hostile`: usual traffic does not do that, however busy. */
final case class PatternReason(name: String, points: Int, detail: String, hostile: Boolean = false) {
  def json: JsObject = Json.obj("name" -> name, "points" -> points, "detail" -> detail, "hostile" -> hostile)
}

object PatternReason {
  def read(json: JsValue): PatternReason = PatternReason(
    (json \ "name").asOpt[String].getOrElse(""),
    (json \ "points").asOpt[Int].getOrElse(0),
    (json \ "detail").asOpt[String].getOrElse(""),
    (json \ "hostile").asOpt[Boolean].getOrElse(false)
  )
}

/** The attack in numbers, over the window it was seen in. */
final case class PatternStats(
    requests: Long,
    expected: Double,
    routeRequests: Long,
    sources: Long,
    targets: Long,
    answered: Long,
    clientErrors: Long,
    refused: Long,
    from: Long,
    to: Long
) {
  def ratio: Double      = requests / math.max(expected, 1.0)
  def share: Double      = if (routeRequests == 0L) 0.0 else requests.toDouble / routeRequests
  def errorRate: Double  = if (answered == 0L) 0.0 else clientErrors.toDouble / answered
  def json: JsObject     = Json.obj(
    "requests"       -> requests,
    "expected"       -> math.round(expected),
    "route_requests" -> routeRequests,
    "sources"        -> sources,
    "targets"        -> targets,
    "answered"       -> answered,
    "client_errors"  -> clientErrors,
    "refused"        -> refused,
    "from"           -> from,
    "to"             -> to
  )
}

object PatternStats {
  def read(json: JsValue): PatternStats = {
    def n(name: String): Long = (json \ name).asOpt[Long].getOrElse(0L)
    PatternStats(
      n("requests"), n("expected").toDouble, n("route_requests"), n("sources"), n("targets"), n("answered"), n("client_errors"), n("refused"), n("from"), n("to")
    )
  }
}

/** A rule that passed its replay: what it matches, how much of the attack, how much of the past. */
final case class RuleProposal(pattern: Pattern, coverage: Double, past: PastReplay) {
  def json: JsObject = Json.obj(
    "pattern"            -> pattern.json,
    "label"              -> pattern.label,
    "coverage"           -> BigDecimal(coverage).setScale(4, BigDecimal.RoundingMode.HALF_UP),
    "collateral"         -> BigDecimal(past.collateral).setScale(6, BigDecimal.RoundingMode.HALF_UP),
    "replayed_requests"  -> past.requests,
    "replayed_windows"   -> past.windows,
    "touched_requests"   -> past.touched,
    "uncertain_requests" -> past.uncertain
  )
}

object RuleProposal {
  def read(json: JsValue): RuleProposal = RuleProposal(
    Pattern.read((json \ "pattern").asOpt[JsObject].getOrElse(Json.obj())),
    (json \ "coverage").asOpt[Double].getOrElse(0.0),
    PastReplay(
      (json \ "replayed_windows").asOpt[Int].getOrElse(0),
      (json \ "replayed_requests").asOpt[Long].getOrElse(0L),
      (json \ "touched_requests").asOpt[Long].getOrElse(0L),
      (json \ "uncertain_requests").asOpt[Long].getOrElse(0L),
      0L
    )
  )
}

/** An attack found in a window: what it is, why, and the rule against it or why there is none. */
final case class PatternFinding(
    pattern: Pattern,
    score: Int,
    reasons: Seq[PatternReason],
    stats: PatternStats,
    samples: Seq[String],
    rule: Either[String, RuleProposal]
) {
  def hostile: Boolean = reasons.exists(_.hostile)
}

/**
 * Finds what changed in a route's traffic, and what the requests behind it have in common.
 *
 * Every combination of attributes the window holds is compared with its own past. Those that surged
 * are descriptions of the same attack at different levels of detail: the most detailed one that still
 * accounts for most of the surge is what the attack has in common. The score adds up reasons a person
 * can read, and the rule is that description, once replayed. No model takes part in any of it.
 */
object PatternDetector {

  /** Attacks told apart in one window of one route. */
  val MaxFindings: Int = 3

  /** How much of the largest surge a description must account for to be about the same attack. */
  private val SameAttack = 0.8

  private val subsets: Seq[Seq[PatternAttribute]] =
    (1 to PatternAttribute.all.size).flatMap(PatternAttribute.all.combinations)

  /** `behind` is what makes the surge, without the usual traffic that answers to the same description. */
  private final case class Group(pattern: Pattern, requests: Long, expected: Double, counts: PatternCounts, behind: PatternCounts) {
    val surplus: Double = requests - expected
  }

  def analyse(window: RouteWindow, history: RouteHistory, settings: DetectorSettings): Seq[PatternFinding] =
    if (history.windows < settings.learningWindows || window.requests < settings.minRequests) Seq.empty
    else {
      // what a verified bot sends is proven to be its own: it is neither an attack nor part of one
      val suspects = window.counts.filter { case (_, c) => c.requests > c.verified }
      def loop(left: Map[PatternKey, PatternCounts], found: Seq[PatternFinding]): Seq[PatternFinding] =
        if (found.size >= MaxFindings) found
        else
          strongest(left, history, settings) match {
            case None         => found
            case Some(attack) =>
              val remaining = left.filterNot { case (k, _) => attack.core.pattern.matches(k) == PatternMatch.Yes }
              loop(remaining, found ++ judge(attack, window, history, settings))
          }
      loop(suspects, Seq.empty)
    }

  private final case class Attack(core: Group, descriptions: Seq[Group], surplus: Double)

  private def strongest(counts: Map[PatternKey, PatternCounts], history: RouteHistory, settings: DetectorSettings): Option[Attack] = {
    val surging = subsets.flatMap { attrs =>
      counts.keys.toSeq
        .filter(k => attrs.forall(k.usable))
        .groupBy(k => attrs.map(k.value))
        .iterator
        .flatMap { case (values, keys) =>
          val requests = keys.iterator.map(k => counts(k).requests).sum
          if (requests < settings.minRequests) None
          else {
            val pattern  = Pattern(attrs.zip(values))
            val expected = history.expected(pattern)
            if (requests < settings.surgeFactor * math.max(expected, 1.0)) None
            else {
              val behind = surplusOf(keys, counts, history)
              Option.when(behind.sources.estimate >= settings.minSources)(
                Group(pattern, requests, expected, keys.iterator.map(counts).foldLeft(PatternCounts.empty)(_.merge(_)), behind)
              )
            }
          }
        }
    }
    Option.when(surging.nonEmpty) {
      val largest      = surging.map(_.surplus).max
      val descriptions = surging.filter(_.surplus >= SameAttack * largest).sortBy(g => (-g.pattern.values.size, -g.surplus))
      Attack(descriptions.head, descriptions, largest)
    }
  }

  /**
   * The keys that account for most of what is above usual.
   *
   * One address hammering the login page is not an attack from everywhere because a hundred people were
   * signing in meanwhile: who takes part is counted on these, and the examples given are theirs.
   */
  private def surplusOf(keys: Seq[PatternKey], counts: Map[PatternKey, PatternCounts], history: RouteHistory): PatternCounts = {
    val above  = keys.map(k => (counts(k), counts(k).requests - history.counts.get(k).map(_.peak).getOrElse(0L))).filter(_._2 > 0L).sortBy(-_._2)
    val enough = SameAttack * above.iterator.map(_._2).sum
    val before = above.scanLeft(0L)(_ + _._2)
    above.zip(before).takeWhile(_._2 < enough).foldLeft(PatternCounts.empty) { case (acc, ((c, _), _)) => acc.merge(c) }
  }

  private def judge(attack: Attack, window: RouteWindow, history: RouteHistory, settings: DetectorSettings): Option[PatternFinding] = {
    val core    = attack.core
    val c       = core.counts
    val stats   = PatternStats(
      requests = core.requests,
      expected = core.expected,
      routeRequests = window.requests,
      sources = core.behind.sources.estimate,
      targets = core.behind.targets.estimate,
      answered = c.answered,
      clientErrors = c.clientErrors,
      refused = c.refused,
      from = window.from,
      to = window.to
    )
    val reasons = reasonsOf(core, stats, window, history, settings)
    val score   = math.max(0, math.min(100, reasons.map(_.points).sum))
    // the same page asked by callers with nothing in common, and served: a crowd, not an attack
    val crowd   = !core.pattern.values.exists(_._1.client) && !reasons.exists(_.hostile)
    Option.when(score >= settings.minScore && !crowd)(
      PatternFinding(core.pattern, score, reasons, stats, core.behind.samples, propose(attack, window, history, settings))
    )
  }

  // not the f interpolator: it writes numbers the way the server's own language does
  private def decimal(v: Double, digits: Int): String = BigDecimal(v).setScale(digits, BigDecimal.RoundingMode.HALF_UP).toString
  private def pct(v: Double, digits: Int = 0): String = s"${decimal(v * 100, digits)}%"

  private def reasonsOf(core: Group, s: PatternStats, window: RouteWindow, history: RouteHistory, settings: DetectorSettings): Seq[PatternReason] = {
    val surge = {
      val points = if (s.ratio >= settings.surgeFactor * 4) 45 else if (s.ratio >= settings.surgeFactor * 2) 40 else 30
      val detail =
        if (s.expected < 1.0) s"${s.requests} requests of a kind this route had not seen in its history"
        else s"${s.requests} requests, ${decimal(s.ratio, 1)} times the most this kind makes in a window"
      Some(PatternReason("surge", points, detail))
    }
    val spread = {
      val points = if (s.sources >= 200) 25 else if (s.sources >= 50) 20 else 10
      Some(PatternReason("distributed", points, s"from about ${s.sources} sources, ${math.max(1L, s.requests / math.max(s.sources, 1L))} requests each"))
    }
    val errors = Option.when(s.answered > 0L && s.errorRate >= 0.5 && s.errorRate >= 3.0 * math.min(history.errorRate, 0.2))(
      PatternReason("errors", 25, s"${pct(s.errorRate)} refused or not found by the backend, usually ${pct(history.errorRate)} on this route", hostile = true)
    )
    // a request still on its way is not refused: the share is large enough to leave those out
    val refused = Option.when(s.refused.toDouble / s.requests >= 0.3)(
      PatternReason("refused", 20, s"${pct(s.refused.toDouble / s.requests)} refused by the gateway, or never answered", hostile = true)
    )
    val sweep = Option.when(s.targets >= 50 && s.targets.toDouble / s.requests >= 0.5)(
      PatternReason("sweep", 15, s"about ${s.targets} different urls, hardly any asked twice")
    )
    val flood = Option.when(s.share >= 0.3)(PatternReason("flood", 15, s"${pct(s.share)} of the whole route"))
    Seq(surge, spread, errors, refused, sweep, flood, renewal(core, window, history)).flatten
  }

  /**
   * A new browser or app version is a new `User-Agent` from many places at once, and nothing more: the
   * traffic it replaces goes away. So a pattern that is only new by its client counts for less.
   */
  private def renewal(core: Group, window: RouteWindow, history: RouteHistory): Option[PatternReason] = {
    val base = core.pattern.without(PatternAttribute.UserAgent, PatternAttribute.Tls)
    if (base.values.size == core.pattern.values.size) None
    else {
      val now   = window.counts.iterator.filter { case (k, _) => base.matches(k) == PatternMatch.Yes }.map(_._2.requests).sum
      val usual = if (base.values.isEmpty) history.peak.toDouble else history.expected(base)
      Option.when(now - usual < 0.5 * core.surplus)(
        PatternReason("same_volume", -30, "only the client is new: the same requests are as many as usual, which a new version of an app looks like too")
      )
    }
  }

  private def propose(attack: Attack, window: RouteWindow, history: RouteHistory, settings: DetectorSettings): Either[String, RuleProposal] = {
    val candidates = attack.descriptions.filter(_.pattern.specific)
    if (candidates.isEmpty) Left("the requests have too little in common for a rule: at least two attributes are needed, one of them about the client")
    else {
      // the most detailed first: a rule that says everything the attack shares is the least likely to touch anyone else
      val tried = candidates.map { g =>
        val coverage = math.min(1.0, g.surplus / attack.surplus)
        val past     = history.replay(g.pattern)
        val bots     = window.counts.iterator.filter { case (k, _) => g.pattern.matches(k) == PatternMatch.Yes }.map(_._2.verified).sum
        if (past.verified + bots > 0L) Left(s"the rule on ${g.pattern.label} would also match a verified bot")
        else if (coverage < settings.minCoverage) Left(s"the rule on ${g.pattern.label} would only cover ${pct(coverage)} of the attack")
        else if (past.collateral > settings.maxCollateral)
          Left(s"the rule on ${g.pattern.label} may have touched ${pct(past.collateral, 2)} of the past traffic, more than ${pct(settings.maxCollateral, 2)}")
        else Right(RuleProposal(g.pattern, coverage, past))
      }
      tried.collectFirst { case Right(p) => Right(p) }.getOrElse(tried.head)
    }
  }
}
