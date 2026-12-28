package com.cloud.apim.otoroshi.extensions.waf.patterns

import com.cloud.apim.otoroshi.extensions.waf.objects.ObjectPaths
import play.api.libs.json.JsObject

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference, LongAdder}
import scala.collection.concurrent.TrieMap

/** The counters of one [[PatternKey]] in one window, and what a response is told to. */
final class PatternCell {

  private val requests     = new LongAdder()
  private val verified     = new LongAdder()
  private val answered     = new LongAdder()
  private val clientErrors = new LongAdder()
  private val serverErrors = new LongAdder()
  private val sources      = new DistinctCounter()
  private val targets      = new DistinctCounter()
  private val samples      = new AtomicReference[Vector[String]](Vector.empty)

  def request(ip: String, target: String, bot: Boolean): Unit = {
    requests.increment()
    if (bot) verified.increment()
    sources.add(Distinct.source(ip))
    targets.add(target)
    val seen = samples.get()
    if (seen.size < PatternCounts.MaxSamples && !seen.contains(ip)) samples.compareAndSet(seen, seen :+ ip)
  }

  def answer(status: Int): Unit = {
    answered.increment()
    if (status >= 400 && status < 500) clientErrors.increment()
    else if (status >= 500) serverErrors.increment()
  }

  def counts: PatternCounts = PatternCounts(
    requests.sum, verified.sum, answered.sum, clientErrors.sum, serverErrors.sum, sources.snapshot, targets.snapshot, samples.get()
  )
}

/** Bounds of what one node keeps in memory and publishes. */
final case class CollectorLimits(maxKeysPerRoute: Int = 2000, maxPathsPerRoute: Int = 300, maxPublishedKeys: Int = 300)

private final class RouteCollector(val routeId: String, val window: Long, limits: CollectorLimits) {

  private val cells    = new TrieMap[PatternKey, PatternCell]()
  private val paths    = new TrieMap[String, Unit]()
  // a TrieMap counts itself by walking through it, which a request cannot afford
  private val size     = new AtomicInteger(0)
  private val pathSize = new AtomicInteger(0)
  val networks         = new TrieMap[String, String]()
  @volatile var name   = ""
  @volatile var settings: JsObject = JsObject.empty
  @volatile var from   = Long.MaxValue
  @volatile var to     = 0L
  @volatile var dirty  = false
  @volatile var closed = false

  private def knownPath(path: String): Boolean =
    paths.contains(path) || (pathSize.get() < limits.maxPathsPerRoute && {
      if (paths.putIfAbsent(path, ()).isEmpty) pathSize.incrementAndGet()
      true
    })

  /** The key to count under: the one given, or one with less detail once there are too many. */
  private def admitted(key: PatternKey): PatternKey = {
    val first = if (knownPath(key.path)) key else key.copy(path = PatternKey.Other)
    def room(k: PatternKey, max: Int): Boolean = cells.contains(k) || size.get() < max
    if (room(first, limits.maxKeysPerRoute)) first
    else {
      val second = first.copy(userAgent = PatternKey.Other)
      if (room(second, limits.maxKeysPerRoute * 5 / 4)) second
      else {
        val third = second.copy(path = PatternKey.Other)
        if (room(third, limits.maxKeysPerRoute * 3 / 2)) third else PatternKey.rest
      }
    }
  }

  def cell(key: PatternKey): PatternCell = {
    val k = admitted(key)
    cells.getOrElse(k, {
      val fresh = new PatternCell()
      cells.putIfAbsent(k, fresh) match {
        case Some(existing) => existing
        case None           => size.incrementAndGet(); fresh
      }
    })
  }

  def snapshot: RouteWindow = {
    val counts = PatternCompaction.compact(cells.iterator.map { case (k, c) => k -> c.counts }.toMap, limits.maxPublishedKeys)(_.requests)(_.merge(_))
    RouteWindow(
      routeId = routeId,
      routeName = name,
      window = window,
      from = from,
      to = to,
      settings = settings,
      networks = counts.keysIterator.map(_.network).toSet.iterator.flatMap(n => networks.get(n).map(n -> _)).toMap,
      counts = counts
    )
  }
}

/**
 * The requests of this node, counted by what they have in common (BEH-7).
 *
 * All of it is in memory and bounded per route: past the bounds a request is still counted, with less
 * detail. This is the only part of the detection a request goes through, and it costs it a few map
 * reads.
 */
final class PatternCollector(windowMillis: Long, limits: CollectorLimits) {

  private val routes = new TrieMap[(String, Long), RouteCollector]()

  def windowOf(now: Long): Long = now / windowMillis

  def observe(
      routeId: String,
      routeName: String,
      settings: JsObject,
      key: PatternKey,
      networkName: Option[String],
      ip: String,
      target: String,
      verifiedBot: Boolean,
      now: Long
  ): PatternCell = {
    val window = windowOf(now)
    val route  = routes.getOrElseUpdate((routeId, window), new RouteCollector(routeId, window, limits))
    route.name = routeName
    route.settings = settings
    if (now < route.from) route.from = now
    if (now > route.to) route.to = now
    networkName.foreach(n => if (!route.networks.contains(key.network)) route.networks.put(key.network, n))
    val cell = route.cell(key)
    cell.request(ip, target, verifiedBot)
    route.dirty = true
    cell
  }

  /**
   * What changed since the last time. A window that has just closed is given once more, with the
   * answers that came after its last request, and forgotten one window later.
   */
  def drain(now: Long): Seq[RouteWindow] = {
    val current = windowOf(now)
    val changed = routes.values.toSeq.filter(r => r.dirty || (r.window < current && !r.closed)).map { r =>
      r.dirty = false
      r.closed = r.window < current
      r.snapshot
    }
    routes.filterInPlace { case ((_, window), _) => window >= current - 1 }
    changed
  }

  def size: Int = routes.size
}

object PatternKeys {

  private val MaxUserAgent = 200
  private val MaxSegments  = 8

  /** What a request is counted as, and what a rule is matched against. */
  def of(method: String, rawPath: String, userAgent: Option[String], network: Option[String], tls: Option[String], tlsExpected: Boolean): PatternKey =
    PatternKey(
      tls = tls.map(clean(_, 100)).filter(_.nonEmpty).getOrElse(if (tlsExpected) PatternKey.None else PatternKey.Unknown),
      network = network.getOrElse(PatternKey.Unknown),
      userAgent = userAgent.map(clean(_, MaxUserAgent)).filter(_.nonEmpty).getOrElse(PatternKey.None),
      method = clean(method.toUpperCase, 20),
      path = path(rawPath)
    )

  /** The path with its identifiers folded, as the API inventory does it. */
  def path(raw: String): String = {
    val parts = ObjectPaths.split(raw)
    val shown = parts.take(MaxSegments).map(p => if (ObjectPaths.idLike(p) || p.length > 32) "{id}" else clean(p, 32))
    shown.mkString("/", "/", if (parts.size > MaxSegments) "/…" else "")
  }

  /** `*` alone means "no longer known" in the counts, so a client that sends it must not be taken for that. */
  private def clean(value: String, max: Int): String = {
    val v = value.filterNot(_.isControl).trim.take(max)
    if (v == PatternKey.Other) "'*'" else v
  }
}
