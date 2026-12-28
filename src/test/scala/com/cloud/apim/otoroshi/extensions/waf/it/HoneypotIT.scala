package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.security.{IdentityRef, SecurityModule}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.IncomingRequestValidatorCloudApimHoneypot
import play.api.libs.json.Json

/** What touching a decoy costs its caller, through a real gateway. */
class HoneypotIT extends munit.FunSuite {

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private val policies = "/apis/waf.extensions.cloud-apim.com/v1/honeypot-policies"

  private def mod: SecurityModule = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.security

  test("a decoy that only logs charges nothing to its caller, one that denies does") {
    // the validators are in the global config, which other suites write as well
    Gateway.theTable.acquire()
    val backend    = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val route      = Gateway.createRoute("honeypot", backend.port, Seq.empty)
    val store      = Gateway.instance.env.datastores.globalConfigDataStore
    def config()   = Gateway.await(store.singleton()(using Gateway.ec, Gateway.instance.env))
    val wasEnabled = config().plugins.enabled
    val decoys     = Seq("monitor", "deny")

    def validators(enabled: Boolean, slots: Seq[NgPluginInstance]): Unit = {
      val gc      = config()
      val plugins = gc.plugins.config.asObject ++ Json.obj("incoming_request_validators" -> slots.map(_.json))
      Gateway.await(store.set(gc.copy(plugins = gc.plugins.copy(enabled = enabled, config = plugins)), None)(using Gateway.ec, Gateway.instance.env))
      Thread.sleep(2000L)
    }

    // the path of the decoy is its own: every other suite goes through the validators meanwhile
    decoys.foreach { action =>
      val id  = s"honeypot-policy_it-$action"
      val res = Gateway.post(
        policies,
        Json.obj("id" -> id, "name" -> id, "description" -> "", "enabled" -> true, "paths" -> Json.arr(s"/honeypot-it-$action"), "action" -> action)
      )
      if (res.status > 299) throw new RuntimeException(s"could not create the honeypot policy: ${res.status} ${res.body}")
    }

    def touch(action: String, ip: String) = {
      val (res, events) = EmittedEvents.of("--")(Gateway.call(route, s"/honeypot-it-$action", headers = Seq("X-Forwarded-For" -> ip)))
      val mine          = EmittedEvents.ofType(events, "CloudApimSecurityEvent").filter(e => (e \ "source" \ "ip").asOpt[String].contains(ip))
      (res.status, mine.map(e => ((e \ "event" \ "category").as[String], (e \ "event" \ "action").as[String], (e \ "event" \ "outcome").as[String])))
    }

    val (watched, refused) = (IdentityRef("ip", "198.51.100.95"), IdentityRef("ip", "198.51.100.96"))
    try {
      validators(
        enabled = true,
        decoys.map(action =>
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[IncomingRequestValidatorCloudApimHoneypot],
            config = NgPluginInstanceConfig(Json.obj("policy" -> s"honeypot-policy_it-$action"))
          )
        )
      )
      assertEquals(touch("monitor", watched.value), (200, Seq(("honeypot", "log", "observed"))))
      assertEquals(mod.incidents.byKey(watched.key).map(i => (i.count, i.enforcedCount)), Some((1, 0)))
      assertEquals(Gateway.await(mod.ledger.scoreOf(watched)), 0L)
      assertEquals(mod.bans.check(watched), None)

      // 100, the default weight, is also the default threshold of the ledger
      assertEquals(touch("deny", refused.value), (404, Seq(("honeypot", "deny", "blocked"))))
      assert(mod.bans.check(refused).exists(_.reason.contains("accumulated threat score 100")), mod.bans.check(refused).toString)
    } finally {
      validators(wasEnabled, Seq.empty)
      Gateway.theTable.release()
      Seq(watched, refused).foreach(ref => Gateway.await(mod.bans.unban(ref)))
      decoys.foreach(action => Gateway.delete(s"$policies/honeypot-policy_it-$action"))
      Gateway.deleteRoute(route)
      backend.stop()
    }
  }
}
