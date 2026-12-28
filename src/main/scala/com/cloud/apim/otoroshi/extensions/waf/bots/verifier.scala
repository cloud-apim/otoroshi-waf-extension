package com.cloud.apim.otoroshi.extensions.waf.bots

import com.cloud.apim.otoroshi.extensions.waf.reputation.{IpParser, RblQuery}
import play.api.Logger

import java.net.{Inet4Address, InetAddress}
import java.util.concurrent.Executors
import javax.naming.NameNotFoundException
import javax.naming.directory.InitialDirContext
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

sealed trait BotVerdict { def name: String }
object BotVerdict {
  case object Verified     extends BotVerdict { val name = "verified"     }
  case object Impersonator extends BotVerdict { val name = "impersonator" }
  case object Unknown      extends BotVerdict { val name = "unknown"      }
}

final case class BotVerificationSettings(
    enabled: Boolean = true,
    positiveTtl: FiniteDuration = 6.hours,
    negativeTtl: FiniteDuration = 15.minutes,
    timeout: FiniteDuration = 2.seconds
)

/**
 * Forward-confirmed reverse DNS.
 *
 * The check the crawler operators themselves document: resolve the address to a name, check the
 * name belongs to them, then resolve that name back and check it returns to the same address. One
 * direction alone proves nothing — a reverse record is set by whoever owns the address block.
 *
 * DNS is blocking and the request path is not allowed to block, so the request path **only reads
 * the cache**. An address seen for the first time answers `Unknown` and schedules the lookup; the
 * next request from that caller has the answer. That is the right trade: a crawler makes thousands
 * of requests, so being one request late costs nothing, and a per-request DNS round trip would cost
 * everything.
 *
 * `nameServer` is where to ask, the servers of the system by default.
 */
class BotVerifier(settings: () => BotVerificationSettings, logger: Logger, nameServer: String = "dns:") {

  private given ExecutionContext =
    ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4, r => {
      val t = new Thread(r, "cloud-apim-bot-rdns")
      t.setDaemon(true)
      t
    }))

  private val cache    = new TrieMap[String, (BotVerdict, Long)]()
  private val inFlight = new TrieMap[String, Boolean]()

  private def keyOf(ip: String, sig: BotSignature): String = s"${sig.name}|$ip"

  def check(ip: String, sig: BotSignature): BotVerdict = {
    val current = settings()
    if (!current.enabled || !sig.verifiable) BotVerdict.Unknown
    else {
      val key = keyOf(ip, sig)
      cache.get(key) match {
        case Some((verdict, until)) if until > System.currentTimeMillis() => verdict
        case _                                                           =>
          schedule(ip, sig, key, current)
          BotVerdict.Unknown
      }
    }
  }

  private def schedule(ip: String, sig: BotSignature, key: String, current: BotVerificationSettings): Unit = {
    if (inFlight.putIfAbsent(key, true).isEmpty) {
      Future {
        val verdict = resolve(ip, sig, current.timeout)
        val ttl     = if (verdict == BotVerdict.Verified) current.positiveTtl else current.negativeTtl
        cache.put(key, (verdict, System.currentTimeMillis() + ttl.toMillis))
        if (verdict == BotVerdict.Impersonator) {
          logger.info(s"$ip claims to be ${sig.name} but its reverse dns does not confirm it")
        }
        verdict
      }.andThen { case _ => inFlight.remove(key) }
      ()
    }
  }

  private def resolve(ip: String, sig: BotSignature, timeout: FiniteDuration): BotVerdict = {
    Try {
      val v4      = IpParser.parseV4(ip).isDefined
      // only an address is asked about, never a name a caller would have sent for one
      val reverse = RblQuery.name(ip, if (v4) "in-addr.arpa" else "ip6.arpa").getOrElse(throw new IllegalArgumentException(s"$ip is not an address"))
      val names   = records(reverse, "PTR", timeout).map(_.toLowerCase.stripSuffix("."))
      val claimed = names.filter(host => sig.rdnsSuffixes.exists(suffix => host.endsWith(suffix.toLowerCase.stripSuffix("."))))
      // forward confirm: the name must come back to the address that presented it
      val address = InetAddress.getByName(ip)
      val family  = if (address.isInstanceOf[Inet4Address]) "A" else "AAAA"
      if (claimed.exists(host => records(host, family, timeout).map(InetAddress.getByName).contains(address))) BotVerdict.Verified
      else BotVerdict.Impersonator
    }.getOrElse {
      // a dns failure is not evidence of impersonation — say nothing rather than accuse
      BotVerdict.Unknown
    }
  }

  /**
   * What the DNS has for a name: empty when it answers that there is nothing, an exception when it does
   * not answer. `InetAddress` cannot be asked, it gives the address back in both cases.
   */
  private def records(name: String, kind: String, timeout: FiniteDuration): Seq[String] =
    // a reverse record holds whatever its owner wrote, and JNDI follows a name that is a url out of the DNS
    if (!RblQuery.validZone(name)) Seq.empty
    else {
      val context = new InitialDirContext(
        new java.util.Hashtable[String, String](
          Map(
            "java.naming.factory.initial"         -> "com.sun.jndi.dns.DnsContextFactory",
            "java.naming.provider.url"            -> nameServer,
            // doubled at each try
            "com.sun.jndi.dns.timeout.initial"    -> timeout.toMillis.toString,
            "com.sun.jndi.dns.timeout.retries"    -> "2"
          ).asJava
        )
      )
      try
        Option(context.getAttributes(name, Array(kind)).get(kind)).toSeq.flatMap(_.getAll.asScala.map(_.toString))
      catch { case _: NameNotFoundException => Seq.empty }
      finally context.close()
    }

  def cached: Int = cache.size

  def forget(): Unit = cache.clear()
}
