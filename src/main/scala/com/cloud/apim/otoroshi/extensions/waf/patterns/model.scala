package com.cloud.apim.otoroshi.extensions.waf.patterns

import play.api.libs.json.*

import scala.util.Try

/**
 * One thing requests are told apart by (BEH-7).
 *
 * The client attributes say who asks, the two others what for. An address is not one of them, on
 * purpose: an attack spread over thousands of them has none in common, and one address is what a ban
 * is for.
 */
final case class PatternAttribute(name: String, label: String, client: Boolean)

object PatternAttribute {
  val Tls: PatternAttribute       = PatternAttribute("tls", "TLS fingerprint", client = true)
  val Network: PatternAttribute   = PatternAttribute("network", "network", client = true)
  val UserAgent: PatternAttribute = PatternAttribute("user_agent", "User-Agent", client = true)
  val Method: PatternAttribute    = PatternAttribute("method", "method", client = false)
  val Path: PatternAttribute      = PatternAttribute("path", "path", client = false)

  val all: Seq[PatternAttribute] = Seq(Tls, Network, UserAgent, Method, Path)

  def of(name: String): Option[PatternAttribute] = all.find(_.name == name)
}

/**
 * What a request is, once folded: identifiers out of the path, the `User-Agent` cut short.
 *
 * [[PatternKey.Unknown]] is a value nobody knows (no fingerprint header, a network in no database).
 * [[PatternKey.Other]] is a value that was known and dropped, to keep the counts bounded: a rule can
 * not say whether it matches, only that it may.
 */
final case class PatternKey(tls: String, network: String, userAgent: String, method: String, path: String) {

  def value(a: PatternAttribute): String = a match {
    case PatternAttribute.Tls       => tls
    case PatternAttribute.Network   => network
    case PatternAttribute.UserAgent => userAgent
    case PatternAttribute.Method    => method
    case _                          => path
  }

  def usable(a: PatternAttribute): Boolean = {
    val v = value(a)
    v != PatternKey.Unknown && v != PatternKey.Other
  }

  def json: JsArray = Json.arr(tls, network, userAgent, method, path)
}

object PatternKey {
  val Unknown: String = ""
  val Other: String   = "*"
  val None: String    = "(none)"

  val rest: PatternKey = PatternKey(Other, Other, Other, Other, Other)

  def read(json: JsValue): Option[PatternKey] = json.asOpt[Seq[String]].filter(_.size == 5).map(v => PatternKey(v(0), v(1), v(2), v(3), v(4)))
}

/** Whether a pattern matches what was counted: `Maybe` when the counts no longer tell. */
enum PatternMatch {
  case Yes, Maybe, No
}

/** Attributes and their values: what an attack has in common, and what a rule matches. */
final case class Pattern(values: Seq[(PatternAttribute, String)]) {

  val attributes: Set[PatternAttribute] = values.map(_._1).toSet

  /** What a rule needs: two attributes, one of them about the client. */
  def specific: Boolean = values.size >= 2 && values.exists(_._1.client)

  def matches(key: PatternKey): PatternMatch =
    values.foldLeft(PatternMatch.Yes) {
      case (PatternMatch.No, _)     => PatternMatch.No
      case (soFar, (attr, wanted))  =>
        key.value(attr) match {
          case v if v == wanted         => soFar
          case v if v == PatternKey.Other => PatternMatch.Maybe
          case _                        => PatternMatch.No
        }
    }

  /** The same attack seen with more or less detail: the values of one are all in the other. */
  def related(other: Pattern): Boolean = {
    val (mine, theirs) = (values.toSet, other.values.toSet)
    mine.subsetOf(theirs) || theirs.subsetOf(mine)
  }

  def without(dropped: PatternAttribute*): Pattern = Pattern(values.filterNot(v => dropped.contains(v._1)))

  def label: String = values.map { case (a, v) => s"${a.label} $v" }.mkString(", ")

  def json: JsObject = JsObject(values.map { case (a, v) => a.name -> JsString(v) })
}

object Pattern {
  def read(json: JsValue): Pattern =
    Pattern(PatternAttribute.all.flatMap(a => (json \ a.name).asOpt[String].filter(_.nonEmpty).map(a -> _)))
}

/**
 * How many different things were seen, without keeping them: the smallest hashes tell (KMV).
 *
 * Exact below [[Distinct.K]], within about a fifth above it, and two nodes' answers merge into the one
 * a single node would have given. A hash is all it keeps of what it counted.
 */
final case class Distinct(mins: Vector[Long]) {

  def estimate: Long =
    if (mins.size < Distinct.K) mins.size.toLong
    else math.round((Distinct.K - 1).toDouble / (mins.last.toDouble / Long.MaxValue.toDouble))

  def merge(o: Distinct): Distinct =
    if (o.mins.isEmpty) this else if (mins.isEmpty) o else Distinct((mins ++ o.mins).distinct.sorted.take(Distinct.K))

  def encoded: String = {
    val buffer = java.nio.ByteBuffer.allocate(mins.size * 8)
    mins.foreach(buffer.putLong)
    java.util.Base64.getEncoder.encodeToString(buffer.array())
  }
}

object Distinct {

  val K: Int          = 32
  val empty: Distinct = Distinct(Vector.empty)

  def decode(s: String): Distinct = Try {
    val buffer = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder.decode(s))
    Distinct(Vector.fill(buffer.remaining() / 8)(buffer.getLong))
  }.getOrElse(empty)

  /** FNV-1a and a finalizer: spread evenly over the positive longs, which is all the estimate asks. */
  def hash(s: String): Long = {
    var h = 0xcbf29ce484222325L
    s.getBytes(java.nio.charset.StandardCharsets.UTF_8).foreach { b =>
      h = (h ^ (b & 0xffL)) * 0x100000001b3L
    }
    h = (h ^ (h >>> 33)) * 0xff51afd7ed558ccdL
    h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L
    (h ^ (h >>> 33)) & Long.MaxValue
  }

  /** A customer line gets a whole IPv6 /64: its addresses are one source, not thousands. */
  def source(ip: String): String =
    if (!ip.contains(':')) ip
    else Try(java.net.InetAddress.getByName(ip).getAddress).toOption.filter(_.length == 16).map(_.take(8).map(b => f"$b%02x").mkString).getOrElse(ip)
}

/** The counting side of [[Distinct]], shared by the requests of one node. */
final class DistinctCounter {

  private val mins              = new java.util.TreeSet[java.lang.Long]()
  @volatile private var ceiling = Long.MaxValue

  def add(value: String): Unit = {
    val h = Distinct.hash(value)
    // past the first hundreds, nearly every hash is above the ceiling: no lock is taken for it
    if (h < ceiling) mins.synchronized {
      if (mins.add(h)) {
        if (mins.size > Distinct.K) mins.pollLast()
        if (mins.size == Distinct.K) ceiling = mins.last()
      }
    }
  }

  def snapshot: Distinct = mins.synchronized {
    Distinct(mins.toArray(Array.empty[java.lang.Long]).iterator.map(_.longValue).toVector)
  }
}

/**
 * What was counted for one [[PatternKey]].
 *
 * `answered` is what came back from the backend. What did not was refused by the gateway, or never
 * answered: `requests - answered`.
 */
final case class PatternCounts(
    requests: Long = 0L,
    verified: Long = 0L,
    answered: Long = 0L,
    clientErrors: Long = 0L,
    serverErrors: Long = 0L,
    sources: Distinct = Distinct.empty,
    targets: Distinct = Distinct.empty,
    samples: Seq[String] = Seq.empty
) {
  def refused: Long = math.max(0L, requests - answered)

  def merge(o: PatternCounts): PatternCounts = PatternCounts(
    requests = requests + o.requests,
    verified = verified + o.verified,
    answered = answered + o.answered,
    clientErrors = clientErrors + o.clientErrors,
    serverErrors = serverErrors + o.serverErrors,
    sources = sources.merge(o.sources),
    targets = targets.merge(o.targets),
    samples = (samples ++ o.samples).distinct.take(PatternCounts.MaxSamples)
  )

  def json: JsObject = Json.obj(
    "n" -> requests,
    "v" -> verified,
    "a" -> answered,
    "c" -> clientErrors,
    "s" -> serverErrors,
    "src" -> sources.encoded,
    "tgt" -> targets.encoded,
    "ips" -> samples
  )
}

object PatternCounts {

  /** Addresses kept as examples of who sent it, for the person who looks into it. */
  val MaxSamples: Int = 5

  val empty: PatternCounts = PatternCounts()

  def read(json: JsValue): PatternCounts = PatternCounts(
    requests = (json \ "n").asOpt[Long].getOrElse(0L),
    verified = (json \ "v").asOpt[Long].getOrElse(0L),
    answered = (json \ "a").asOpt[Long].getOrElse(0L),
    clientErrors = (json \ "c").asOpt[Long].getOrElse(0L),
    serverErrors = (json \ "s").asOpt[Long].getOrElse(0L),
    sources = (json \ "src").asOpt[String].map(Distinct.decode).getOrElse(Distinct.empty),
    targets = (json \ "tgt").asOpt[String].map(Distinct.decode).getOrElse(Distinct.empty),
    samples = (json \ "ips").asOpt[Seq[String]].getOrElse(Seq.empty)
  )
}

object PatternCompaction {

  /**
   * At most about `max` keys: the busiest as they are, the others with less detail.
   *
   * The `User-Agent` goes first, being what an attacker varies for free, then the path, then the rest.
   * Nothing is dropped from the totals, and what lost its detail says so.
   */
  def compact[A](entries: Map[PatternKey, A], max: Int)(size: A => Long)(merge: (A, A) => A): Map[PatternKey, A] =
    if (entries.size <= max) entries
    else {
      def fold(in: Iterable[(PatternKey, A)])(f: PatternKey => PatternKey): Map[PatternKey, A] =
        in.foldLeft(Map.empty[PatternKey, A]) { case (acc, (k, v)) => acc.updatedWith(f(k))(c => Some(c.map(merge(_, v)).getOrElse(v))) }
      def split(in: Map[PatternKey, A], keep: Int) = in.toSeq.sortBy(e => -size(e._2)).splitAt(keep)
      val (kept, tail)      = split(entries, max / 2)
      val (coarse, coarser) = split(fold(tail)(_.copy(userAgent = PatternKey.Other)), max / 4)
      val (last, rest)      = split(fold(coarser)(_.copy(userAgent = PatternKey.Other, path = PatternKey.Other)), max / 4)
      val all               = kept ++ coarse ++ last ++ fold(rest)(_ => PatternKey.rest).toSeq
      fold(all)(identity)
    }
}

/** What one node saw of one route in one window, or what every node did once merged. */
final case class RouteWindow(
    routeId: String,
    routeName: String,
    window: Long,
    from: Long,
    to: Long,
    settings: JsObject,
    networks: Map[String, String],
    counts: Map[PatternKey, PatternCounts]
) {

  lazy val requests: Long     = counts.values.iterator.map(_.requests).sum
  lazy val answered: Long     = counts.values.iterator.map(_.answered).sum
  lazy val clientErrors: Long = counts.values.iterator.map(_.clientErrors).sum

  def merge(o: RouteWindow): RouteWindow = {
    val newest = if (o.to >= to) o else this
    copy(
      routeName = newest.routeName,
      settings = newest.settings,
      from = math.min(from, o.from),
      to = math.max(to, o.to),
      networks = networks ++ o.networks,
      counts = o.counts.foldLeft(counts) { case (acc, (k, v)) => acc.updatedWith(k)(c => Some(c.map(_.merge(v)).getOrElse(v))) }
    )
  }

  def json: JsObject = Json.obj(
    "route_id"   -> routeId,
    "route_name" -> routeName,
    "window"     -> window,
    "from"       -> from,
    "to"         -> to,
    "settings"   -> settings,
    "networks"   -> networks,
    "counts"     -> JsArray(counts.toSeq.map { case (k, c) => c.json ++ Json.obj("k" -> k.json) })
  )
}

object RouteWindow {
  def read(json: JsValue): Option[RouteWindow] = Try {
    RouteWindow(
      routeId = (json \ "route_id").as[String],
      routeName = (json \ "route_name").asOpt[String].getOrElse(""),
      window = (json \ "window").as[Long],
      from = (json \ "from").asOpt[Long].getOrElse(0L),
      to = (json \ "to").asOpt[Long].getOrElse(0L),
      settings = (json \ "settings").asOpt[JsObject].getOrElse(Json.obj()),
      networks = (json \ "networks").asOpt[Map[String, String]].getOrElse(Map.empty),
      counts = (json \ "counts").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(c => PatternKey.read((c \ "k").get).map(_ -> PatternCounts.read(c))).toMap
    )
  }.toOption
}
