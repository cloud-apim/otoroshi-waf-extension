package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.security.{Fail2Ban, IdentityRef, SecurityModule}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimFail2Ban
import play.api.libs.json.{JsObject, JsValue, Json}

import scala.concurrent.duration.*

/** Who the fail2ban plugin refuses and who it counts, through a real gateway. */
class Fail2BanIT extends munit.FunSuite {

  override val munitTimeout = Duration(5, "min")

  private def mod: SecurityModule = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.security

  private def withRoute(id: String, status: Int, config: JsObject)(f: NgRoute => Unit): Unit = {
    val backend = new TestBackend(status = status)(using Gateway.system, Gateway.mat, Gateway.ec)
    val route   = Gateway.createRoute(
      id,
      backend.port,
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[CloudApimFail2Ban], config = NgPluginInstanceConfig(config)))
    )
    try f(route)
    finally {
      Gateway.deleteRoute(route)
      backend.stop()
    }
  }

  private def statusFrom(route: NgRoute, ip: String): Int = Gateway.call(route, headers = Seq("X-Forwarded-For" -> ip)).status

  // counting is off the response path
  private def bannedAfter(route: NgRoute, ip: String, calls: Int): Boolean = {
    (1 to calls).foreach { _ =>
      statusFrom(route, ip)
      Thread.sleep(200L)
    }
    mod.bans.check(IdentityRef("ip", ip)).isDefined
  }

  test("a dry run lets a banned caller through, and says once that it would have refused it") {
    val ref = IdentityRef("ip", "198.51.100.91")
    Gateway.await(mod.bans.ban(ref, 1.hour, "banned from another route", Seq(Fail2Ban.tag)))
    try {
      withRoute("fail2ban-dry", 200, Json.obj("dry_run" -> true)) { route =>
        val (statuses, events) = EmittedEvents.of(route.id)((1 to 3).map(_ => statusFrom(route, ref.value)))
        assertEquals(statuses, Seq(200, 200, 200))
        val security: Seq[JsValue] = EmittedEvents.ofType(events, "CloudApimSecurityEvent")
        assertEquals(security.size, 1, security.toString)
        assertEquals((security.head \ "event" \ "category").as[String], "fail2ban")
        assertEquals((security.head \ "event" \ "action").as[String], "ban")
        assertEquals((security.head \ "event" \ "outcome").as[String], "observed")
        assert((security.head \ "message").as[String].startsWith(s"would have refused ${ref.key}"), security.head.toString)
      }
      withRoute("fail2ban-armed", 200, Json.obj("dry_run" -> false)) { route =>
        assertEquals(statusFrom(route, ref.value), 403)
      }
    } finally Gateway.await(mod.bans.unban(ref))
  }

  test("an address is ignored by itself, whatever the counter key is") {
    val config = Json.obj(
      "dry_run"       -> false,
      "max_retry"     -> 2,
      "fabric_weight" -> 0,
      "ignored"       -> Json.arr("Cidr(198.51.100.0/24)", "Ip(192.0.2.92)", "Ip(2001:db8:92::1)", "Cidr(2001:db8:93::/48)")
    )
    val watched = "203.0.113.92"
    try
      withRoute("fail2ban-ignored", 401, config) { route =>
        Seq("198.51.100.92", "192.0.2.92", "2001:db8:92:0:0:0:0:1", "2001:db8:93::1").foreach { ip =>
          assertEquals(bannedAfter(route, ip, 3), false, ip)
        }
        assertEquals(bannedAfter(route, watched, 3), true)
      }
    finally Gateway.await(mod.bans.unban(IdentityRef("ip", watched)))
  }

  test("the other forms are read against the counter key") {
    val config = Json.obj(
      "dry_run"       -> false,
      "max_retry"     -> 2,
      "fabric_weight" -> 0,
      "counter_key"   -> "${req.headers.x-probe}-${req.ip}",
      "ignored"       -> Json.arr("uptime-*")
    )
    withRoute("fail2ban-ignored-key", 401, config) { route =>
      val ip = "203.0.113.93"
      (1 to 3).foreach { _ =>
        Gateway.call(route, headers = Seq("X-Forwarded-For" -> ip, "X-Probe" -> "uptime"))
        Thread.sleep(200L)
      }
      assertEquals(mod.bans.check(IdentityRef("ip", ip)), None)
    }
  }
}
