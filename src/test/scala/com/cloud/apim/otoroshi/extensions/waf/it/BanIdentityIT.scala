package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.it.StudioApiClient.*
import com.cloud.apim.otoroshi.extensions.waf.security.{IdentityRef, SecurityModule}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimThreatGate
import play.api.libs.json.*

import scala.concurrent.duration.*

/** An operator bans whoever they typed, through the routes of the console and a real gateway. */
class BanIdentityIT extends munit.FunSuite {

  override val munitTimeout = Duration(5, "min")

  private val security = "/api/extensions/cloud-apim/extensions/waf/security"
  private val policies = "/apis/waf.extensions.cloud-apim.com/v1/threat-policies"
  private val policy   = "threat-policy_ban-identity-it"

  private var backend: TestBackend = null
  private var route: NgRoute       = null

  private def mod: SecurityModule = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.security

  override def beforeAll(): Unit = {
    backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val res = Gateway.post(
      policies,
      Json.obj("id" -> policy, "name" -> policy, "description" -> "", "enabled" -> true, "dry_run" -> false, "tiers" -> Json.arr(), "exemptions" -> Json.arr())
    )
    if (res.status > 299) throw new RuntimeException(s"could not create the threat policy: ${res.status} ${res.body}")
    // the module reads policies from its own state, refreshed on the extension's sync tick
    Thread.sleep(2000L)
    route = Gateway.createRoute(
      "ban-identity",
      backend.port,
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[CloudApimThreatGate], config = NgPluginInstanceConfig(Json.obj("policy" -> policy))))
    )
  }

  override def afterAll(): Unit = {
    Gateway.deleteRoute(route)
    Gateway.delete(s"$policies/$policy")
    backend.stop()
  }

  private def ask(action: String, ref: String): JsValue =
    send(superKey, "POST", s"$security/$action", Json.obj("ref" -> ref, "duration_seconds" -> 60, "reason" -> "it")).json

  private def statusFrom(ip: String): Int = Gateway.call(route, headers = Seq("X-Forwarded-For" -> ip)).status

  private def listed(action: String, field: String): Seq[String] =
    (get(superKey, s"$security/$action").json \ field).as[Seq[JsObject]].map(b => (b \ "key").as[String])

  test("a bare address is an ip, whatever its version") {
    Seq("198.51.100.81", "2001:db8:81::1").foreach { address =>
      assertEquals(statusFrom(address), 200)
      val banned = ask("_ban", address)
      assertEquals((banned \ "done").as[Boolean], true, banned.toString)
      assertEquals((banned \ "ban" \ "ref").as[JsValue], Json.obj("kind" -> "ip", "value" -> address))
      assertEquals(statusFrom(address), 403, address)
      assertEquals((ask("_unban", address) \ "done").as[Boolean], true)
      assertEquals(statusFrom(address), 200, address)
    }
  }

  test("an IPv6 address is the same caller however it is written") {
    // the way the jvm writes the address of a socket, and the way people do
    val (long, short) = ("2001:db8:82:0:0:0:0:1", "2001:DB8:82::1")
    ask("_ban", short)
    assertEquals(statusFrom(long), 403)
    assertEquals((ask("_extend", long) \ "done").as[Boolean], true)
    Gateway.await(mod.bans.refresh())
    assertEquals(statusFrom(long), 403)
    ask("_unban", long)
    Gateway.await(mod.bans.refresh())
    assertEquals(statusFrom(long), 200)

    ask("_ban", long)
    assertEquals(statusFrom(long), 403)
    ask("_allow", short)
    assertEquals(statusFrom(long), 200, "allowlisted, and released")
    assertEquals((ask("_ban", long) \ "refused").asOpt[String], Some("allowlisted"))
    ask("_disallow", long)
    Gateway.await(mod.allowlist.refresh())
    assertEquals(mod.allowlist.check(IdentityRef("ip", long)), None)
  }

  test("a kind that does not exist is refused, and the ones that do are named") {
    Seq("adress:198.51.100.83", "198.51.100.0/24", "2001:db8::/32", "somebody").foreach { ref =>
      Seq("_ban", "_allow", "_unban", "_extend", "_disallow", "_ledger").foreach { action =>
        val res   = ask(action, ref)
        val error = (res \ "error").asOpt[String].getOrElse("")
        assertEquals((res \ "done").as[Boolean], false, s"$action $ref: $res")
        Seq("ip", "apikey", "user", "fingerprint").foreach(kind => assert(error.contains(kind), s"$action $ref: $error"))
      }
    }
    val pair = send(superKey, "POST", s"$security/_ban", Json.obj("kind" -> "adress", "value" -> "198.51.100.83", "duration_seconds" -> 60)).json
    assertEquals((pair \ "done").as[Boolean], false, pair.toString)
    assertEquals((send(superKey, "POST", s"$security/_ban", Json.obj("duration_seconds" -> 60)).json \ "error").as[String], "no identity provided")
  }

  test("what is held under an odd kind already is still listed, and can be removed") {
    val odd = Seq(IdentityRef("2001", "db8:84::1"), IdentityRef("adress", "198.51.100.84"))
    odd.foreach { ref =>
      Gateway.await(mod.bans.ban(ref, 1.hour, "before the kinds were checked"))
      Gateway.await(mod.allowlist.allow(ref, "before the kinds were checked", "it"))
      assert(listed("_bans", "bans").contains(ref.key))
      assert(listed("_allowlist", "entries").contains(ref.key))
      assertEquals((ask("_unban", ref.key) \ "done").as[Boolean], true)
      assertEquals((ask("_disallow", ref.key) \ "done").as[Boolean], true)
    }
    Gateway.await(mod.bans.refresh())
    Gateway.await(mod.allowlist.refresh())
    odd.foreach { ref =>
      assertEquals(mod.bans.check(ref), None)
      assertEquals(mod.allowlist.check(ref), None)
    }
  }
}
