package com.cloud.apim.otoroshi.extensions.waf.reputation

import com.cloud.apim.otoroshi.extensions.waf.rules.RuleCatalog
import org.apache.pekko.actor.{Actor, Props}
import otoroshi.env.Env
import otoroshi.events.AnalyticEvent
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

/**
 * Relays WAF detections into CrowdSec.
 *
 * The WAF plugin already publishes every rule match as a `CloudApimWafTrailEvent`; subscribing to
 * the analytics event stream picks those up without the WAF plugin knowing this exists, which is
 * what makes Otoroshi a genuine CrowdSec detector rather than only an enforcement point — a CRS
 * match is information CrowdSec has no other way to learn.
 *
 * Matching is done on the event's `@type` string rather than its class, so this module never has
 * to depend on the plugins package.
 */
class WafDetectionRelay(module: ReputationModule, logger: Logger)(using env: Env) extends Actor {
  override def receive: Receive = {
    case evt: AnalyticEvent if evt.`@type` == WafDetectionRelay.eventType =>
      try {
        module.onWafDetection(evt.toJson)
      } catch {
        case err: Throwable => logger.error("could not relay a waf detection to crowdsec", err)
      }
    case _                                                                => ()
  }
}

object WafDetectionRelay {

  val eventType: String = "CloudApimWafTrailEvent"

  def props(module: ReputationModule, logger: Logger)(using env: Env): Props =
    Props(new WafDetectionRelay(module, logger))

  /**
   * The caller's address, as Otoroshi resolved it.
   *
   * Read from nowhere else: the peer of the connection can be a load balancer, a forwarded header can
   * be forged, and what is done with this address is to accuse someone.
   */
  def clientIp(event: JsValue): Option[String] =
    event
      .select("client_ip")
      .asOptString
      .map(_.trim)
      .filter(ip => IpParser.parseV4(ip).isDefined || IpParser.parseV6(ip).isDefined)

  private def detections(event: JsValue): Seq[JsValue] =
    (event \ "events")
      .asOpt[JsArray]
      .map(_.value.toSeq)
      .getOrElse(Seq.empty)
      .filter(m => RuleCatalog.isDetection((m \ "rule_id").asOpt[Int], (m \ "msg").asOpt[String]))

  /**
   * Whether the event holds anything against its caller.
   *
   * Being emitted is not enough: under the core rule set every request gives one, clean or not, for the
   * setup and scoring rules that ran on it.
   */
  def detected(event: JsValue): Boolean = (event \ "block").asOpt[JsObject].isDefined || detections(event).nonEmpty

  /** The route the detection happened on, when the event carries one. */
  def route(event: JsValue): (Option[String], Option[String]) = (
    (event \ "route" \ "id").asOpt[String],
    (event \ "route" \ "name").asOpt[String]
  )

  /** A short, human-readable reason, since it lands in a CrowdSec alert an operator will read. */
  def message(event: JsValue, enforced: Boolean): String = {
    val matches  = detections(event)
    val detected = matches.flatMap(m => (m \ "rule_id").asOpt[Int]).distinct.take(5)
    val rules    = if (detected.isEmpty) (event \ "block" \ "rule_id").asOpt[Int].toSeq else detected
    val reason   = (event \ "block" \ "msg")
      .asOpt[String]
      .orElse(matches.headOption.flatMap(m => (m \ "msg").asOpt[String]))
      .filter(m => m.nonEmpty && m != "--")
    val verb     = if (enforced) "blocked" else "detected"
    val rulePart = if (rules.isEmpty) "" else s" (rules ${rules.mkString(", ")})"
    s"otoroshi waf $verb a request${rulePart}${reason.map(r => s": $r").getOrElse("")}"
  }
}
