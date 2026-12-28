package com.cloud.apim.otoroshi.extensions.waf.it

import otoroshi.models.{ApiKey, EntityLocation}
import otoroshi.next.models.*
import play.api.libs.json.*

import java.util.UUID

/** An Otoroshi `Api` with plans, in front of a local backend, on `<id>.oto.tools`. */
object TestApis {

  private val subscriptions = "/apis/apis.otoroshi.io/v1/apisubscriptions"

  private given env: otoroshi.env.Env                = Gateway.instance.env
  private given ec: scala.concurrent.ExecutionContext = Gateway.ec

  /** A published plan, carrying the given plugins. */
  def plan(id: String, kind: String, plugins: Seq[NgPluginInstance] = Seq.empty): ApiPlan = ApiPlan(
    Json.obj(
      "id"                             -> id,
      "name"                           -> id,
      "status"                         -> "published",
      "access_mode_configuration_type" -> kind,
      "access_mode_configuration"      -> Json.obj(),
      "plugins"                        -> ApiPlanPlugins(NgPlugins(plugins), overrides = false).json
    )
  )

  /** The deployed api and its route. `flow` are the plugins of the route itself. */
  def deploy(id: String, backendPort: Int, plans: Seq[ApiPlan], flow: Seq[NgPluginInstance] = Seq.empty): (Api, NgRoute) = {
    val backend = ApiBackend.empty.copy(
      backend = NgRoute.fake.backend.copy(
        targets = Seq(NgTarget(hostname = "127.0.0.1", port = backendPort, id = "local.target", tls = false))
      )
    )
    val chain   = ApiFlows.empty.copy(plugins = NgPlugins(ApiFlows.empty.plugins.slots ++ flow))
    val api     = Api(
      location = EntityLocation.default,
      id = s"api_$id",
      name = id,
      description = "",
      domain = s"$id.oto.tools",
      contextPath = "",
      version = "0.0.1",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq("default"),
      state = ApiPublished,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting(),
      backends = Seq(backend),
      flows = Seq(chain),
      plans = plans,
      routes = Seq(
        ApiRoute(
          id = s"apiroute_${UUID.randomUUID()}",
          frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("/"))),
          flowRef = chain.id,
          backend = backend.id
        )
      )
    )
    // straight to the datastore: the admin api enforces the state transitions of an api
    Gateway.await(env.datastores.apiDataStore.set(api))
    def route   = env.proxyState.allRoutes().find(_.apiRef.exists(_.id == api.id))
    val until   = System.currentTimeMillis() + 20000L
    while (route.isEmpty && System.currentTimeMillis() < until) Thread.sleep(200L)
    // the router follows the state
    Thread.sleep(1500L)
    (api, route.getOrElse(throw new RuntimeException(s"the route of api $id did not come")))
  }

  def undeploy(api: Api): Unit = {
    Gateway.await(env.datastores.apiDataStore.delete(api))
    Thread.sleep(500L)
  }

  /** A subscription to a plan of kind `apikey`: its id, and the key minted for it. */
  def subscribe(api: Api, plan: String): (String, ApiKey) = {
    val template = Gateway.await(Gateway.admin(s"$subscriptions/_template").get()).json.as[JsObject]
    val res      = Gateway.post(
      subscriptions,
      template ++ Json.obj(
        "id"                -> s"api-subscription_${UUID.randomUUID()}",
        "api_ref"           -> api.id,
        "plan_ref"          -> plan,
        "subscription_kind" -> "apikey",
        "status"            -> "enabled"
      )
    )
    if (res.status > 299) throw new RuntimeException(s"could not subscribe: ${res.status} ${res.body}")
    val id       = (res.json \ "id").as[String]
    val stored   = Gateway.await(Gateway.admin(s"$subscriptions/$id").get()).json
    val clientId = (stored \ "token_refs").as[Seq[JsValue]].flatMap(r => (r \ "apikey").asOpt[String]).head
    val key      = Gateway.await(env.datastores.apiKeyDataStore.findById(clientId)).get
    Thread.sleep(1500L)
    (id, key)
  }

  def unsubscribe(id: String, key: ApiKey): Unit = {
    Gateway.delete(s"$subscriptions/$id")
    Gateway.delete(s"/api/apikeys/${key.clientId}")
    ()
  }

  def credentials(key: ApiKey): Seq[(String, String)] =
    Seq("Otoroshi-Client-Id" -> key.clientId, "Otoroshi-Client-Secret" -> key.clientSecret)
}
