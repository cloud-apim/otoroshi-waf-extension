package com.cloud.apim.otoroshi.extensions.waf.security

import otoroshi.env.Env
import otoroshi.next.models.ApiRef
import otoroshi.utils.{IpAddressMatcher, IpAddresses, TypedMap}
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.typedmap.TypedKey
import play.api.mvc.RequestHeader

import scala.util.Try

/**
 * One way of naming the caller.
 *
 * A request can be identified several ways at once — by address, by apikey, by session — and a ban
 * or a threat record attaches to one of them specifically. Keeping them as separate refs rather
 * than collapsing to a single string is what lets a policy ban an apikey without banning the shared
 * NAT address behind it.
 */
final case class IdentityRef(kind: String, value: String) {
  def key: String   = s"$kind:$value"
  def json: JsValue = Json.obj("kind" -> kind, "value" -> value)

  /**
   * What two refs are compared on.
   *
   * An IPv6 address has many spellings: a socket gives `2001:db8:0:0:0:0:0:1` where a person writes
   * `2001:db8::1`. The key keeps the one it was given, this is the same for all of them.
   */
  lazy val caller: String =
    if (kind == IdentityRef.Ip) s"$kind:${IpAddressMatcher.canonical(value)}" else key
}

object IdentityRef {
  val Ip: String          = "ip"
  val ApiKey: String      = "apikey"
  val User: String        = "user"
  val Fingerprint: String = "fingerprint"

  private val kinds: Seq[String] = Seq(Ip, ApiKey, User, Fingerprint)

  /** Reads a key back, whatever its kind. What a person typed goes through [[read]]. */
  def parse(key: String): Option[IdentityRef] = key.split(":", 2) match {
    case Array(kind, value) if kind.nonEmpty && value.nonEmpty => Some(IdentityRef(kind, value))
    case _                                                     => None
  }

  /** Reads what a person typed: a kind and a value, or an address alone. Says why when it is neither. */
  def read(typed: String): Either[String, IdentityRef] = {
    val text = typed.trim
    // an address first: an IPv6 one has a ':' of its own, which does not come after a kind
    if (IpAddresses.isAddress(text)) Right(IdentityRef(Ip, text))
    else
      parse(text)
        .filter(ref => kinds.contains(ref.kind))
        .toRight(s"'$text' is not an identity: use ip, apikey, user or fingerprint and a value, as in ip:1.2.3.4, or an address alone")
  }

  /**
   * The identity a call names as `ref`, as `kind` and `value`, or as `ip`. None when it names none.
   *
   * `held` is what a store has already: it can be named by its key even when its kind is refused
   * today, or nobody could remove it.
   */
  def named(call: JsValue, held: => Seq[IdentityRef] = Seq.empty): Option[Either[String, IdentityRef]] =
    (call \ "ref")
      .asOpt[String]
      .orElse(for {
        kind  <- (call \ "kind").asOpt[String]
        value <- (call \ "value").asOpt[String]
      } yield s"$kind:$value")
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(text => held.find(_.key == text).map(Right(_)).getOrElse(read(text)))
      .orElse((call \ "ip").asOpt[String].map(_.trim).filter(_.nonEmpty).map(ip => Right(IdentityRef(Ip, ip))))
}

final case class ClientIdentity(
    ip: String,
    apikey: Option[String] = None,
    user: Option[String] = None,
    fingerprint: Option[String] = None,
    // on a call to an `Api`, the plan the engine selected for it, and the subscription of its key
    apiRef: Option[ApiRef] = None
) {

  /** Ordered most specific first, so a policy can prefer banning an apikey over an address. */
  lazy val refs: Seq[IdentityRef] = Seq(
    apikey.map(IdentityRef(IdentityRef.ApiKey, _)),
    user.map(IdentityRef(IdentityRef.User, _)),
    fingerprint.map(IdentityRef(IdentityRef.Fingerprint, _)),
    Some(ip).filter(_.nonEmpty).map(IdentityRef(IdentityRef.Ip, _))
  ).flatten

  def primary: IdentityRef = refs.headOption.getOrElse(IdentityRef(IdentityRef.Ip, ip))

  /**
   * The address, or its whole /64 when it is an IPv6 one: what a customer line gets, so its
   * addresses are one caller for whoever counts callers.
   */
  lazy val source: String =
    if (!ip.contains(':') || !IpAddresses.isAddress(ip)) ip
    else
      Try(java.net.InetAddress.getByName(ip).getAddress).toOption
        .filter(_.length == 16)
        .map(_.take(8).grouped(2).map(b => f"${((b(0) & 0xff) << 8) | (b(1) & 0xff)}%x").mkString("", ":", "::/64"))
        .getOrElse(ip)

  def json: JsValue = Json.obj(
    "ip"          -> ip,
    "apikey"      -> apikey,
    "user"        -> user,
    "fingerprint" -> fingerprint,
    "refs"        -> JsArray(refs.map(_.json))
  )
}

object ClientIdentity {

  /**
   * Built from whatever the gateway has established so far.
   *
   * Called at several points in the request, and the later the call, the richer the result — an
   * apikey is only known once the apikey plugin has run. Callers hold on to the identity they were
   * given rather than assuming it is complete.
   */
  def from(request: RequestHeader, attrs: TypedMap)(using env: Env): ClientIdentity = {
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    ClientIdentity(
      ip = request.theIpAddress,
      apikey = apikey.map(_.clientId),
      user = attrs.get(otoroshi.plugins.Keys.UserKey).map(_.email),
      fingerprint = attrs.get(ThreatKeys.FingerprintKey),
      apiRef = apikey.flatMap(_.apiRef)
    )
  }
}

/**
 * One reason to distrust the caller, contributed by one detector.
 *
 * `weight` is the contribution to the score; `confidence` scales it down when the detector is
 * unsure, so a probabilistic signal can be published honestly instead of being rounded up to a
 * certainty it does not have.
 */
final case class ThreatSignal(
    source: String,
    kind: String,
    weight: Int,
    tag: String,
    confidence: Double = 1.0,
    detail: Option[String] = None,
    at: Long = System.currentTimeMillis()
) {
  def effectiveWeight: Int = math.round(weight * math.max(0.0, math.min(1.0, confidence))).toInt
  def json: JsValue        = Json.obj(
    "source"           -> source,
    "kind"             -> kind,
    "weight"           -> weight,
    "effective_weight" -> effectiveWeight,
    "tag"              -> tag,
    "confidence"       -> confidence,
    "detail"           -> detail,
    "at"               -> at
  )
}

object ThreatSignal {
  // the two verdicts the rule engine publishes. Named here rather than as literals at the emission
  // and scoring sites because the threat policy weighs them by tag: one drifted string and a WAF
  // block would silently fall back to its own weight instead of the policy's.
  val WafBlocked: String = "waf:blocked"
  val WafMatch: String   = "waf:match"

  /** BEH-8: the source of a temporary rule's signal. What it refuses is not charged to the ledger. */
  val PatternSource: String = "patterns"
}

/**
 * The shared judgement every detector writes to and one component reads.
 *
 * Additive and capped rather than a maximum, so several weak signals can add up to something worth
 * acting on — which is the whole reason for having a bus instead of letting each detector decide
 * alone. Full attribution is kept so any decision can be explained after the fact.
 */
final case class ThreatScore(identity: ClientIdentity, signals: List[ThreatSignal]) {

  lazy val score: Int          = math.min(100, signals.map(_.effectiveWeight).sum)
  lazy val tags: Seq[String]   = signals.map(_.tag).distinct
  lazy val sources: Seq[String] = signals.map(_.source).distinct

  def isEmpty: Boolean  = signals.isEmpty
  def nonEmpty: Boolean = signals.nonEmpty

  def withSignal(signal: ThreatSignal): ThreatScore = copy(signals = signals :+ signal)
  def withIdentity(other: ClientIdentity): ThreatScore = copy(identity = other)

  def json: JsValue = Json.obj(
    "score"    -> score,
    "identity" -> identity.json,
    "tags"     -> tags,
    "sources"  -> sources,
    "signals"  -> JsArray(signals.map(_.json))
  )
}

object ThreatScore {
  def empty(identity: ClientIdentity): ThreatScore = ThreatScore(identity, List.empty)
}

object ThreatKeys {

  /** The accumulator, carried for the life of the request. */
  val ScoreKey: TypedKey[ThreatScore] = TypedKey[ThreatScore]("cloud-apim.security.ThreatScore")

  /**
   * Published by a fingerprinting module when one exists. Declared here so `ClientIdentity` can
   * pick it up without the identity model depending on a module that may never be installed.
   */
  val FingerprintKey: TypedKey[String] = TypedKey[String]("cloud-apim.security.Fingerprint")

  /** The name of the crawler the bot guard has proven the caller to be, whatever its policy does with it. */
  val VerifiedBotKey: TypedKey[String] = TypedKey[String]("cloud-apim.security.VerifiedBot")

  /** Set by the response engine once it has acted, so nothing acts twice on the same request. */
  val DecisionKey: TypedKey[ThreatDecision] = TypedKey[ThreatDecision]("cloud-apim.security.Decision")
}

/**
 * The contribution API.
 *
 * Detectors call `contribute` and never decide anything themselves. Plugin execution within a
 * request is sequential, so a read-modify-write on the attrs map is safe here.
 */
object ThreatBus {

  def identity(attrs: TypedMap): Option[ClientIdentity] = attrs.get(ThreatKeys.ScoreKey).map(_.identity)

  def current(attrs: TypedMap): Option[ThreatScore] = attrs.get(ThreatKeys.ScoreKey)

  def scoreOf(attrs: TypedMap): Int = attrs.get(ThreatKeys.ScoreKey).map(_.score).getOrElse(0)

  /** Ensures an accumulator exists, refreshing the identity if the caller knows more than before. */
  def start(attrs: TypedMap, identity: ClientIdentity): ThreatScore = {
    val next = attrs.get(ThreatKeys.ScoreKey) match {
      case Some(existing) => existing.withIdentity(identity)
      case None           => ThreatScore.empty(identity)
    }
    attrs.put(ThreatKeys.ScoreKey -> next)
    next
  }

  def contribute(attrs: TypedMap, identity: ClientIdentity, signal: ThreatSignal): ThreatScore = {
    val next = attrs.get(ThreatKeys.ScoreKey).getOrElse(ThreatScore.empty(identity)).withSignal(signal)
    attrs.put(ThreatKeys.ScoreKey -> next)
    next
  }

  /**
   * Keeps the last word of each detector, when some ran twice on this request.
   *
   * Two signals of the same source with the same tag are one observation made twice, not two reasons
   * to distrust the caller.
   */
  def dropRepeated(attrs: TypedMap): Unit =
    attrs.get(ThreatKeys.ScoreKey).foreach { score =>
      val kept = score.signals.reverse.distinctBy(s => (s.source, s.tag)).reverse
      if (kept.size < score.signals.size) attrs.put(ThreatKeys.ScoreKey -> score.copy(signals = kept))
    }

  def contributeAll(attrs: TypedMap, identity: ClientIdentity, signals: Seq[ThreatSignal]): ThreatScore = {
    val next = signals.foldLeft(attrs.get(ThreatKeys.ScoreKey).getOrElse(ThreatScore.empty(identity)))((acc, signal) => acc.withSignal(signal))
    attrs.put(ThreatKeys.ScoreKey -> next)
    next
  }
}
