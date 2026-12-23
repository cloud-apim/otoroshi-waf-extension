package com.cloud.apim.otoroshi.extensions.waf.patterns

import play.api.libs.json.*

import scala.collection.concurrent.TrieMap
import scala.util.Try

/** What a [[PatternKey]] usually is: its requests over the period, and its busiest window. */
final case class PastCounts(requests: Long, peak: Long, verified: Long) {
  def merge(o: PastCounts): PastCounts = PastCounts(requests + o.requests, math.max(peak, o.peak), verified + o.verified)

  /** Two keys folded into one were busy at different times, or at the same one: the most it can be. */
  def fold(o: PastCounts): PastCounts = PastCounts(requests + o.requests, peak + o.peak, verified + o.verified)
}

/**
 * The past of one route, a day or several merged: what a pattern is compared with, and what a rule is
 * replayed on (BEH-8).
 *
 * It keeps counts and no request. Traffic that matched a detected attack is left out of it, so an
 * attack that lasts is never learned as usual.
 */
final case class RouteHistory(
    windows: Int = 0,
    requests: Long = 0L,
    peak: Long = 0L,
    answered: Long = 0L,
    clientErrors: Long = 0L,
    counts: Map[PatternKey, PastCounts] = Map.empty
) {

  def merge(o: RouteHistory): RouteHistory = RouteHistory(
    windows = windows + o.windows,
    requests = requests + o.requests,
    peak = math.max(peak, o.peak),
    answered = answered + o.answered,
    clientErrors = clientErrors + o.clientErrors,
    counts = o.counts.foldLeft(counts) { case (acc, (k, v)) => acc.updatedWith(k)(c => Some(c.map(_.merge(v)).getOrElse(v))) }
  )

  /** This day, with one more window in it, the traffic of the `except` patterns apart. */
  def learn(window: RouteWindow, except: Seq[Pattern], max: Int): RouteHistory = {
    val usual = window.counts.filter { case (k, _) => !except.exists(_.matches(k) == PatternMatch.Yes) }
    val total = usual.values.iterator.map(_.requests).sum
    if (total == 0L) this
    else {
      val merged = merge(
        RouteHistory(
          windows = 1,
          requests = total,
          peak = total,
          answered = usual.values.iterator.map(_.answered).sum,
          clientErrors = usual.values.iterator.map(_.clientErrors).sum,
          counts = usual.map { case (k, c) => k -> PastCounts(c.requests, c.requests, c.verified) }
        )
      )
      merged.copy(counts = PatternCompaction.compact(merged.counts, max)(_.requests)(_.fold(_)))
    }
  }

  def errorRate: Double = if (answered == 0L) 0.0 else clientErrors.toDouble / answered

  // every description of a window is looked up here: one pass over the past per set of attributes, not per description
  private val sums = new TrieMap[Seq[PatternAttribute], Map[Seq[String], (Long, Long)]]()

  private def sumsOf(attributes: Seq[PatternAttribute]): Map[Seq[String], (Long, Long)] =
    sums.getOrElseUpdate(
      attributes,
      counts.toSeq
        .filter { case (k, _) => attributes.forall(k.value(_) != PatternKey.Other) }
        .groupMapReduce { case (k, _) => attributes.map(k.value) } { case (_, c) => (c.peak, c.requests) } { case ((p, r), (q, s)) => (p + q, r + s) }
    )

  /** The requests a pattern makes in a busy window: its busiest, never less than its average. */
  def expected(pattern: Pattern): Double =
    if (windows == 0) 0.0
    else {
      val (attributes, values) = PatternAttribute.all.flatMap(a => pattern.values.find(_._1 == a)).unzip
      val (peaks, total)       = sumsOf(attributes).getOrElse(values, (0L, 0L))
      math.max(math.min(peaks, peak).toDouble, total.toDouble / windows)
    }

  /** What a rule would have done to the past. What the counts cannot tell is counted against it. */
  def replay(pattern: Pattern): PastReplay = {
    val hits = counts.toSeq.map { case (k, c) => (pattern.matches(k), c) }
    PastReplay(
      windows = windows,
      requests = requests,
      touched = hits.collect { case (PatternMatch.Yes, c) => c.requests }.sum,
      uncertain = hits.collect { case (PatternMatch.Maybe, c) => c.requests }.sum,
      verified = hits.collect { case (PatternMatch.Yes, c) => c.verified }.sum
    )
  }

  def json: JsObject = Json.obj(
    "w" -> windows,
    "n" -> requests,
    "p" -> peak,
    "a" -> answered,
    "c" -> clientErrors,
    "t" -> JsArray(counts.toSeq.map { case (k, c) => k.json ++ Json.arr(c.requests, c.peak, c.verified) })
  )
}

object RouteHistory {

  val empty: RouteHistory = RouteHistory()

  def read(json: JsValue): RouteHistory = RouteHistory(
    windows = (json \ "w").asOpt[Int].getOrElse(0),
    requests = (json \ "n").asOpt[Long].getOrElse(0L),
    peak = (json \ "p").asOpt[Long].getOrElse(0L),
    answered = (json \ "a").asOpt[Long].getOrElse(0L),
    clientErrors = (json \ "c").asOpt[Long].getOrElse(0L),
    counts = (json \ "t").asOpt[Seq[JsArray]].getOrElse(Seq.empty).flatMap { t =>
      Try {
        val v = t.value
        PatternKey(v(0).as[String], v(1).as[String], v(2).as[String], v(3).as[String], v(4).as[String]) ->
          PastCounts(v(5).as[Long], v(6).as[Long], v(7).as[Long])
      }.toOption
    }.toMap
  )
}

/** A rule run on the past of its route. */
final case class PastReplay(windows: Int, requests: Long, touched: Long, uncertain: Long, verified: Long) {

  /** The most of the usual traffic the rule may have touched, from 0 to 1. */
  def collateral: Double = if (requests == 0L) 1.0 else (touched + uncertain).toDouble / requests
}
