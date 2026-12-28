package com.cloud.apim.otoroshi.extensions.waf.it

import com.cloud.apim.otoroshi.extensions.waf.access.BackofficeAccess
import com.cloud.apim.otoroshi.extensions.waf.security.*
import com.cloud.apim.otoroshi.extensions.waf.tuning.{MatchedTarget, TuningSample}
import org.joda.time.DateTime
import org.mindrot.jbcrypt.BCrypt
import otoroshi.models.*
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins.CloudApimWaf
import play.api.libs.json.*
import play.api.libs.ws.{WSCookie, WSResponse}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String

import scala.concurrent.Await
import scala.concurrent.duration.*

/**
 * What a person reads on the extension's backoffice routes: what is about the routes and the entities
 * their rights let them read, and nothing of the others.
 *
 * Everything the suite creates carries one marker, in its name or its content, and belongs to a team.
 * Every read of the extension is then asked by someone of that team, and by people who are not.
 */
class BackofficeReadsIT extends munit.FunSuite {

  override val munitTimeout = Duration(5, "min")

  private given otoroshi.env.Env                 = Gateway.instance.env
  private given scala.concurrent.ExecutionContext = Gateway.ec

  private def ext: CloudApimWafExtension = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get

  private val marker   = s"reads${java.util.UUID.randomUUID().toString.take(8)}"
  private val password = "backoffice-reads-it"
  private val root     = "/extensions/cloud-apim/extensions/waf"
  private val group    = "/apis/waf.extensions.cloud-apim.com/v1"
  private val caller   = ClientIdentity(ip = "203.0.113.171", user = Some(s"$marker@callers.it"))
  private val ref      = caller.refs.head

  private val superAdmin = s"super@$marker.it"
  // a reader of the team, someone of another team of the tenant, and an admin of another tenant
  private val member     = s"member@$marker.it"
  private val neighbour  = s"neighbour@$marker.it"
  private val stranger   = s"stranger@$marker.it"

  private var cookies: Map[String, Seq[WSCookie]] = Map.empty
  private var backend: TestBackend                = null
  private var route: NgRoute                      = null

  private def of(plural: String): String = s"${plural}_$marker"

  private val location = Json.obj("tenant" -> "default", "teams" -> Json.arr("reads-team"))
  private val rule     = s"""SecRule ARGS "@contains $marker" "id:7201,phase:1,deny,status:403,msg:'$marker'""""
  private val spec     = Json.stringify(
    Json.obj(
      "openapi" -> "3.0.0",
      "info"    -> Json.obj("title" -> marker, "version" -> "1"),
      "paths"   -> Json.obj(s"/$marker" -> Json.obj("get" -> Json.obj("responses" -> Json.obj("200" -> Json.obj("description" -> "ok")))))
    )
  )
  private val nowhere  = "http://127.0.0.1:1/list"
  private val entities = Seq(
    "waf-configs"       -> Json.obj("block" -> false, "rules" -> Json.arr("SecRuleEngine On", rule)),
    "waf-rulesets"      -> Json.obj("rules" -> Json.arr(rule.replace("7201", "7202"))),
    // says which rule does not compile, quoting it
    "broken"            -> Json.obj("rules" -> Json.arr(s"""SecRule ARGS "@contains $marker" "id:7203,phase:1,deny""")),
    "api-contracts"     -> Json.obj("spec" -> spec),
    "threat-policies"   -> Json.obj(),
    "bot-policies"      -> Json.obj("robots_extra" -> s"# $marker"),
    "threat-feeds"      -> Json.obj("url" -> nowhere, "action" -> "monitor"),
    "asn-databases"     -> Json.obj("url" -> nowhere),
    "geo-databases"     -> Json.obj("url" -> nowhere),
    "crowdsec-bouncers" -> Json.obj("lapi_url" -> nowhere, "api_key" -> "k"),
    "rule-feeds"        -> Json.obj("url" -> nowhere, "allow_unsigned" -> true)
  )

  private def register(username: String, rights: UserRights): Unit = {
    val admin = SimpleOtoroshiAdmin(
      username = username,
      password = BCrypt.hashpw(password, BCrypt.gensalt()),
      label = username,
      createdAt = DateTime.now(),
      typ = OtoroshiAdminType.SimpleAdmin,
      metadata = Map.empty,
      rights = rights,
      adminEntityValidators = Map.empty
    )
    Await.result(Gateway.instance.env.datastores.simpleAdminDataStore.registerUser(admin), 10.seconds)
    val res = Gateway.await(
      Gateway.ws
        .url(s"http://127.0.0.1:${Gateway.port}/bo/simple/login")
        .withHttpHeaders("Host" -> Gateway.instance.env.backOfficeHost, "Content-Type" -> "application/json")
        .post(Json.stringify(Json.obj("username" -> username, "password" -> password)))
    )
    assertEquals(res.status, 200, s"could not log in as $username: ${res.body}")
    cookies = cookies + (username -> res.cookies.toSeq)
  }

  private def call(who: String, method: String, path: String, body: JsValue = JsNull): WSResponse = {
    val req = Gateway.ws
      .url(s"http://127.0.0.1:${Gateway.port}$root/$path")
      .withHttpHeaders("Host" -> Gateway.instance.env.backOfficeHost, "Accept" -> "application/json")
      .withCookies(cookies(who)*)
      .withFollowRedirects(false)
      .withMethod(method)
    Gateway.await(
      if (body == JsNull) req.execute()
      else req.addHttpHeaders("Content-Type" -> "application/json").withBody(Json.stringify(body)).execute()
    )
  }

  private def text(res: WSResponse): String = res.body

  private def plural(name: String): String = if (name == "broken") "waf-rulesets" else name

  override def beforeAll(): Unit = {
    def rights(tenant: String, team: String, write: Boolean) = UserRights(Seq(UserRight(TenantAccess(tenant, true, write), Seq(TeamAccess(team, true, write)))))
    register(superAdmin, UserRights.superAdmin)
    register(member, rights("default", "reads-team", write = false))
    register(neighbour, rights("default", "another-team", write = true))
    register(stranger, rights("elsewhere", "*", write = true))
    backend = new TestBackend()(using Gateway.system, Gateway.mat, Gateway.ec)
    route = Gateway.createRoute(marker, backend.port, Seq.empty, location = EntityLocation(TenantId.default, Seq(TeamId("reads-team"))))
    entities.foreach { case (name, fields) =>
      val template = Gateway.await(Gateway.admin(s"$group/${plural(name)}/_template").get()).json.as[JsObject]
      val res      = Gateway.post(s"$group/${plural(name)}", template ++ Json.obj("id" -> of(name), "name" -> marker, "enabled" -> true, "_loc" -> location) ++ fields)
      assert(res.status < 300, s"could not create ${of(name)}: ${res.status} ${res.body}")
    }
    Await.result(ext.syncStates(), 30.seconds)

    val decision = ThreatDecision(ThreatAction.Deny, 80, None, dryRun = false, reason = "it")
    ext.security.record("waf", caller, decision, Seq(marker), JsArray(), Some(route.id), Some(route.name), s"$marker was here")
    Await.result(ext.security.bans.ban(ref, 5.minutes, marker, Seq("manual"), timeline = ext.security.incidents.byKey(ref.key).toSeq.flatMap(_.timeline)), 10.seconds)
    Await.result(ext.security.allowlist.allow(IdentityRef(IdentityRef.User, s"allowed-$marker"), marker, superAdmin), 10.seconds)
    ext.tuning.store.record(
      TuningSample(
        id = of("sample"),
        at = System.currentTimeMillis(),
        configRef = of("waf-configs"),
        routeId = Some(route.id),
        routeName = Some(route.name),
        ruleId = 7201,
        msg = Some(marker),
        phase = 1,
        target = MatchedTarget.parse("ARGS:comment"),
        matchedValue = Some(marker),
        method = "GET",
        path = s"/$marker",
        blocked = false
      )
    )
    Await.result(ext.learning.aggregator.start(of("waf-configs")), 10.seconds)
    ()
  }

  override def afterAll(): Unit = {
    Await.result(ext.learning.aggregator.discard(of("waf-configs")), 10.seconds)
    Await.result(ext.security.bans.unban(ref), 10.seconds)
    Await.result(ext.security.allowlist.remove(IdentityRef(IdentityRef.User, s"allowed-$marker")), 10.seconds)
    ext.security.incidents.forget(ref.key)
    entities.foreach { case (name, _) => Gateway.delete(s"$group/${plural(name)}/${of(name)}") }
    if (route != null) Gateway.deleteRoute(route)
    if (backend != null) backend.stop()
    val admins = Gateway.instance.env.datastores.simpleAdminDataStore
    Seq(superAdmin, member, neighbour, stranger).foreach(u => Await.result(admins.deleteUser(u), 10.seconds))
  }

  // what each read says of the marked route and entities, for who may read them
  private val lists = Seq(
    "security/_status",
    "security/_posture",
    "security/_bans",
    "security/_incidents",
    "security/_api_report",
    s"security/_api_report?route_ids=route_$marker",
    "tuning/_matches",
    "learning/_running",
    "reputation/_status",
    "feeds/_status"
  )

  private val questions = Seq(
    "security/_contract_check" -> Json.obj("id" -> of("api-contracts")),
    "security/_simulate"       -> Json.obj("policy" -> of("threat-policies"), "score" -> 50),
    "security/_robots_txt"     -> Json.obj("policy" -> of("bot-policies")),
    "tuning/_propose"          -> Json.obj("sample_id" -> of("sample")),
    "tuning/_propose"          -> Json.obj("config_ref" -> of("waf-configs"), "rule_id" -> 7201),
    "utils/_compile"           -> Json.obj("rulesets" -> Json.arr(of("broken"))),
    "utils/_rules"             -> Json.obj("ids" -> Json.arr(7201, 7202))
  )

  private val noisy =
    """SecRule ARGS "@rx plan-[0-9]+" "id:7204,phase:1,deny,status:403,log,msg:'plan code',logdata:'Matched Data: %{MATCHED_VAR} found within %{MATCHED_VAR_NAME}: %{MATCHED_VAR}'""""

  // an answer may repeat the id it was asked about, and nothing else
  private def says(res: WSResponse, body: JsValue = JsNull): Boolean = {
    val asked = (body \\ "id").toSeq ++ (body \\ "policy") ++ (body \\ "sample_id") ++ (body \\ "config_ref") ++ (body \\ "rulesets").flatMap(_.as[Seq[JsValue]])
    asked.flatMap(_.asOpt[String]).foldLeft(text(res))((said, id) => said.replace(id, "")).contains(marker)
  }

  test("a list says what is about the routes and the entities of its reader") {
    lists.foreach { path =>
      Seq(superAdmin, member).foreach { who =>
        val res = call(who, "GET", path)
        assertEquals(res.status, 200, s"$path as $who: ${res.body}")
        assert(says(res), s"$path says nothing to $who: ${text(res).take(500)}")
      }
      Seq(neighbour, stranger).foreach { who =>
        val res = call(who, "GET", path)
        assertEquals(res.status, 200, s"$path as $who: ${res.body}")
        assert(!says(res), s"$path tells $who about someone else: ${text(res).take(2000)}")
      }
    }
  }

  test("no other list says anything of them") {
    ext.backofficeAuthRoutes()
      .filter(r => r.method == "GET" && !BackofficeAccess.pages.contains(r.path) && !BackofficeAccess.needsSuperAdmin(r) && !r.path.contains(":"))
      .map(_.path.stripPrefix(s"$root/"))
      .foreach { path =>
        val res = call(stranger, "GET", path)
        // the page of the studio says who is signed in, and the address of this one carries the marker
        assert(!text(res).replace(stranger, "").contains(marker), s"$path: ${text(res).take(2000)}")
      }
  }

  test("a question about an entity is answered to who may read it") {
    questions.foreach { case (path, body) =>
      Seq(superAdmin, member).foreach { who =>
        val res = call(who, "POST", path, body)
        assertEquals(res.status, 200, s"$path as $who: ${res.body}")
        assert(says(res, body), s"$path says nothing to $who: ${text(res).take(500)}")
      }
      Seq(neighbour, stranger).foreach { who =>
        val res = call(who, "POST", path, body)
        assert(!says(res, body), s"$path tells $who about someone else: ${res.status} ${text(res).take(2000)}")
      }
    }
  }

  test("the report of a learning window is for who may read the config, about the routes they may read") {
    // a config every team of the tenant uses, seen on a route of the team and on one of another
    val ref    = of("waf-configs")
    val shared = s"$ref-shared"
    val made   = Gateway.post(s"$group/waf-configs", Gateway.await(Gateway.admin(s"$group/waf-configs/_template").get()).json.as[JsObject] ++
      Json.obj("id" -> shared, "name" -> "shared", "enabled" -> true, "block" -> false, "rules" -> Json.arr("SecRuleEngine On", noisy),
        "_loc" -> Json.obj("tenant" -> "default", "teams" -> Json.arr("*"))))
    assert(made.status < 300, text(made))
    Await.result(ext.syncStates(), 30.seconds)
    val waf    = NgPluginInstance(NgPluginHelper.pluginId[CloudApimWaf], config = NgPluginInstanceConfig(Json.obj("ref" -> shared)))
    val ours   = Gateway.createRoute(s"ours-$marker", backend.port, Seq(waf), location = EntityLocation(TenantId.default, Seq(TeamId("reads-team"))))
    val theirs = Gateway.createRoute(s"theirs-$marker", backend.port, Seq(waf), location = EntityLocation(TenantId.default, Seq(TeamId("another-team"))))
    try {
      Await.result(ext.learning.aggregator.start(shared), 10.seconds)
      def seen(on: NgRoute, path: String): Unit = assertEquals(Gateway.call(on, s"$path?comment=plan-1").status, 200)
      seen(ours, "/mine")
      seen(theirs, "/theirs")
      seen(ours, "/both")
      seen(theirs, "/both")

      def entries(who: String): Map[String, JsObject] = {
        val res = call(who, "POST", "learning/_report", Json.obj("config_ref" -> shared))
        assertEquals(res.status, 200, res.body)
        (res.json \ "entries").as[Seq[JsObject]].map(e => (e \ "path").as[String] -> e).toMap
      }
      def samples(e: JsObject): Seq[String]           = (e \ "samples").as[Seq[String]]

      val all  = entries(superAdmin)
      assertEquals(all.keySet, Set("/mine", "/theirs", "/both"))
      assertEquals(samples(all("/both")), Seq("plan-1"))
      val some = entries(member)
      assertEquals(some.keySet, Set("/mine", "/both"))
      assertEquals(samples(some("/mine")), Seq("plan-1"))
      assertEquals(samples(some("/both")), Seq.empty)
      assertEquals((some("/both") \ "routes").as[Seq[String]], Seq(ours.id))
      assertEquals(entries(neighbour).keySet, Set("/theirs", "/both"))

      Seq(shared, ref).foreach(id => assertEquals(call(stranger, "POST", "learning/_report", Json.obj("config_ref" -> id)).status, 400))
      assertEquals(call(neighbour, "POST", "learning/_report", Json.obj("config_ref" -> ref)).status, 400)
      assertEquals(call(member, "POST", "learning/_report", Json.obj("config_ref" -> ref)).status, 200)
    } finally {
      Await.result(ext.learning.aggregator.discard(shared), 10.seconds)
      Seq(ours, theirs).foreach(Gateway.deleteRoute)
      Gateway.deleteWafConfig(shared)
    }
  }

  test("what a caller did elsewhere is counted, and not shown") {
    val other = Gateway.createRoute(s"other-$marker", backend.port, Seq.empty, location = EntityLocation(TenantId.default, Seq(TeamId("another-team"))))
    try {
      ext.security.record("waf", caller, ThreatDecision(ThreatAction.Deny, 90, None, dryRun = false, reason = "it"), Seq.empty, JsArray(), Some(other.id), Some(other.name), "seen elsewhere")
      val seen = (call(neighbour, "GET", "security/_incidents").json \ "incidents").as[Seq[JsObject]].find(i => (i \ "key").as[String] == ref.key).get
      assertEquals((seen \ "timeline").as[Seq[JsObject]].map(e => (e \ "route_id").as[String]), Seq(other.id))
      assertEquals((seen \ "timeline_elsewhere").as[Int], 1)
      assertEquals((seen \ "routes").as[Seq[String]], Seq(other.name))
    } finally Gateway.deleteRoute(other)
  }

  test("who is allowed everywhere, and what is held against callers, is read by a super admin") {
    Seq(member, neighbour, stranger).foreach { who =>
      assertEquals(call(who, "GET", "security/_allowlist").status, 403, who)
      assertEquals(call(who, "POST", "security/_ledger", Json.obj("ref" -> ref.key)).status, 403, who)
      assertEquals(call(who, "POST", "security/_ledger", Json.obj()).status, 403, who)
    }
    assert(text(call(superAdmin, "GET", "security/_allowlist")).contains(marker))
    assertEquals(call(superAdmin, "POST", "security/_ledger", Json.obj("ref" -> ref.key)).status, 200)
  }

  test("the api report of the admin api is about the routes its key may read") {
    val path = s"/api/extensions/cloud-apim/waf/api/_report"
    val keys = Seq(
      StudioApiClient.Key(s"reads-member-$marker")   -> (StudioApiClient.teamRights("reads-team", write = false), "default", true),
      StudioApiClient.Key(s"reads-stranger-$marker") -> (Json.arr(Json.obj("tenant" -> "elsewhere:rw", "teams" -> Json.arr("*:rw"))), "elsewhere", false)
    )
    keys.foreach { case (key, (rights, _, _)) => StudioApiClient.createKey(key, rights) }
    try {
      Gateway.await(Gateway.instance.env.proxyState.sync())
      assert(text(StudioApiClient.get(StudioApiClient.superKey, path)).contains(route.id))
      keys.foreach { case (key, (_, tenant, reads)) =>
        Seq(path, s"$path?route_ids=${route.id}").foreach { asked =>
          val res = Gateway.await(StudioApiClient.as(key, asked, "Otoroshi-Tenant" -> tenant).get())
          assertEquals(res.status, 200, res.body)
          assertEquals(text(res).contains(route.id), reads, s"$asked as ${key.id}")
        }
      }
    } finally keys.foreach { case (key, _) => StudioApiClient.deleteKey(key) }
  }

  test("the workspaces list the routes of their reader") {
    val res = call(stranger, "GET", "studio/workspaces")
    assertEquals(res.status, 200, res.body)
    assert(!says(res), text(res).take(2000))
    assert(says(call(member, "GET", "studio/workspaces")))
  }
}
