package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.security.IdentityRef
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.{CloudApimWaf, IncomingRequestValidatorCloudApimWaf}
import play.api.libs.json.{JsValue, Json}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Who a WAF detection is held against, through a real gateway: in the incidents, and at CrowdSec. */
class WafRelayIT extends munit.FunSuite {

  override val munitTimeout = 5.minutes

  /** The part of a CrowdSec Local API a bouncer talks to, keeping the alerts it is sent. */
  private final class Lapi {
    private val alerts  = new ConcurrentLinkedQueue[JsValue]()
    private val binding = Await.result(
      Http()(using Gateway.system)
        .newServerAt("127.0.0.1", 0)
        .bind { request =>
          request.entity
            .toStrict(5.seconds)(using Gateway.mat)
            .map { entity =>
              val answer = request.uri.path.toString match {
                case "/v1/watchers/login" => Json.obj("token" -> "a-token")
                case "/v1/alerts"         =>
                  Json.parse(entity.data.utf8String).as[Seq[JsValue]].foreach(alerts.add)
                  Json.arr("1")
                case _                    => Json.obj("new" -> Json.arr(), "deleted" -> Json.arr())
              }
              HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, Json.stringify(answer)))
            }(using Gateway.ec)
        },
      10.seconds
    )
    def url: String                    = s"http://127.0.0.1:${binding.localAddress.getPort}"
    def about(ip: String): Seq[String] =
      alerts.asScala.toSeq.filter(a => (a \ "source" \ "value").as[String] == ip).map(a => (a \ "message").as[String])
    def stop(): Unit                   = { Await.result(binding.unbind(), 10.seconds); () }
  }

  private val bouncers  = "/apis/waf.extensions.cloud-apim.com/v1/crowdsec-bouncers"
  private val bouncerId = s"crowdsec-bouncer_${java.util.UUID.randomUUID().toString.take(8)}"
  private val injection = "/books?id=1%27%20OR%20%271%27%3D%271%27%20UNION%20SELECT%20password%20FROM%20users%20--"

  private var lapi: Lapi           = null
  private var backend: TestBackend = null

  override def beforeAll(): Unit = {
    lapi = new Lapi()
    backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    val res = Gateway.post(
      bouncers,
      Json.obj(
        "id"                    -> bouncerId,
        "name"                  -> "waf-relay-it",
        "description"           -> "",
        "enabled"               -> true,
        "lapi_url"              -> lapi.url,
        "api_key"               -> "a-key",
        "push_enabled"          -> true,
        "push_machine_id"       -> "a-machine",
        "push_password"         -> "a-password",
        "push_interval_seconds" -> 2,
        "push_waf_detections"   -> true,
        // the most talkative setting: what must not be reported has to stay out on its own
        "push_waf_monitored"    -> true
      )
    )
    if (res.status > 299) throw new RuntimeException(s"could not create the bouncer: ${res.status} ${res.body}")
    // the module reads bouncers from its own state, refreshed on the extension's sync tick
    Thread.sleep(2000L)
  }

  override def afterAll(): Unit = {
    Gateway.delete(s"$bouncers/$bouncerId")
    if (backend != null) backend.stop()
    if (lapi != null) lapi.stop()
  }

  private def wafConfig(block: Boolean, rules: Seq[String]): String = Gateway.createWafConfig(
    Json.obj(
      "id"                  -> s"waf-config_${java.util.UUID.randomUUID().toString.take(8)}",
      "name"                -> "waf-relay-it",
      "description"         -> "",
      "enabled"             -> true,
      "block"               -> block,
      "inspect_input_body"  -> false,
      "inspect_output_body" -> false,
      "rules"               -> rules
    )
  )

  private def withRoute(name: String, block: Boolean, rules: Seq[String])(f: NgRoute => Unit): Unit = {
    val waf   = wafConfig(block, rules)
    val route = Gateway.createRoute(
      name,
      backend.port,
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[CloudApimWaf], config = NgPluginInstanceConfig(Json.obj("ref" -> waf))))
    )
    try f(route)
    finally {
      Gateway.deleteRoute(route)
      Gateway.deleteWafConfig(waf)
    }
  }

  private val crs = Seq("@import_preset crs", "SecRuleEngine On")

  // a caller of its own per case. The peer of the connection is 127.0.0.1 for all of them
  private def callers(events: Seq[JsValue]): Seq[String] =
    EmittedEvents.ofType(events, "CloudApimWafTrailEvent").map(e => (e \ "client_ip").as[String]).distinct

  private def call(route: NgRoute, ip: String, path: String): (Int, Seq[JsValue]) = {
    val (res, events) = EmittedEvents.of(route.id)(
      Gateway.call(route, path, headers = Seq("User-Agent" -> "Mozilla/5.0 (X11; Linux x86_64)", "Accept" -> "application/json", "X-Forwarded-For" -> ip))
    )
    (res.status, events)
  }

  // as (category, enforced)
  private def incidentOf(ip: String): Seq[(String, Boolean)] =
    Gateway.instance.env.adminExtensions
      .extension[CloudApimWafExtension]
      .get
      .security
      .incidents
      .byKey(IdentityRef("ip", ip).key)
      .toSeq
      .flatMap(_.timeline)
      .map(e => (e.category, e.enforced))

  private def reported(ip: String): Seq[String] = {
    val deadline = System.currentTimeMillis() + 30000L
    while (lapi.about(ip).isEmpty && System.currentTimeMillis() < deadline) Thread.sleep(200L)
    lapi.about(ip)
  }

  test("a block is held against the caller behind the proxy, once") {
    withRoute("waf-relay-block", block = true, crs) { route =>
      val (status, events) = call(route, "198.51.100.71", injection)
      assertEquals(status, 400)
      assertEquals(callers(events), Seq("198.51.100.71"))
      assertEquals(incidentOf("198.51.100.71"), Seq(("waf", true)))
      val alerts           = reported("198.51.100.71")
      assertEquals(alerts.size, 1)
      assert(alerts.head.startsWith("otoroshi waf blocked a request (rules 942100"), alerts.head)
    }
  }

  test("in monitoring a detection is held against its caller, and a clean request against nobody") {
    withRoute("waf-relay-monitor", block = false, crs) { route =>
      // first, so that its alert would be sent before the one waited for below
      val (_, clean)       = call(route, "198.51.100.72", "/books?page=1")
      assertEquals(callers(clean), Seq("198.51.100.72"))
      val (status, events) = call(route, "198.51.100.73", injection)
      assertEquals(status, 200)
      assertEquals(callers(events), Seq("198.51.100.73"))
      assertEquals(incidentOf("198.51.100.73"), Seq(("waf", false)))
      assert(reported("198.51.100.73").head.startsWith("otoroshi waf detected a request (rules 942100"))
      assertEquals(incidentOf("198.51.100.72"), Seq.empty[(String, Boolean)])
      assertEquals(lapi.about("198.51.100.72"), Seq.empty[String])
    }
  }

  test("a detection on a response has a caller too") {
    val onResponse = Seq("SecRuleEngine On", """SecRule RESPONSE_STATUS "@streq 200" "id:9103,phase:3,deny,status:502,msg:'on the response'"""")
    withRoute("waf-relay-response", block = true, onResponse) { route =>
      val (status, events) = call(route, "198.51.100.74", "/")
      assertEquals(status, 502)
      assertEquals(callers(events), Seq("198.51.100.74"))
      assertEquals(incidentOf("198.51.100.74"), Seq(("waf", true)))
    }
  }

  test("the validator that runs before routing names the caller, not the peer of the connection") {
    // it is in the global config, which other suites write as well
    Gateway.theTable.acquire()
    // matches this test alone: every other suite goes through it meanwhile
    val waf        = wafConfig(
      block = true,
      Seq("SecRuleEngine On", """SecRule ARGS:waf_relay_it "@streq 1" "id:9104,phase:1,deny,status:403,msg:'before routing'"""")
    )
    val route      = Gateway.createRoute("waf-relay-early", backend.port, Seq.empty)
    val store      = Gateway.instance.env.datastores.globalConfigDataStore
    def config()   = Gateway.await(store.singleton()(using Gateway.ec, Gateway.instance.env))
    val wasEnabled = config().plugins.enabled

    def validators(enabled: Boolean, slots: Seq[NgPluginInstance]): Unit = {
      val gc      = config()
      val plugins = gc.plugins.config.asObject ++ Json.obj("incoming_request_validators" -> slots.map(_.json))
      Gateway.await(store.set(gc.copy(plugins = gc.plugins.copy(enabled = enabled, config = plugins)), None)(using Gateway.ec, Gateway.instance.env))
      Thread.sleep(1500L)
    }

    try {
      val slot       = NgPluginInstance(
        plugin = NgPluginHelper.pluginId[IncomingRequestValidatorCloudApimWaf],
        config = NgPluginInstanceConfig(Json.obj("ref" -> waf))
      )
      validators(enabled = true, slots = Seq(slot))
      val (res, all) = EmittedEvents.of("--")(Gateway.call(route, "/?waf_relay_it=1", headers = Seq("X-Forwarded-For" -> "198.51.100.75")))
      assertEquals(res.status, 403)
      assertEquals(callers(all.filter(e => Json.stringify(e).contains("9104"))), Seq("198.51.100.75"))
      assertEquals(incidentOf("198.51.100.75"), Seq(("waf", true)))
      assertEquals(reported("198.51.100.75"), Seq("otoroshi waf blocked a request (rules 9104): before routing"))
    } finally {
      validators(enabled = wasEnabled, slots = Seq.empty)
      Gateway.theTable.release()
      Gateway.deleteRoute(route)
      Gateway.deleteWafConfig(waf)
    }
  }
}
