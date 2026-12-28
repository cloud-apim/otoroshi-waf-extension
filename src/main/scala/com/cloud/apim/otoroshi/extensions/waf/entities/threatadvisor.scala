package com.cloud.apim.otoroshi.extensions.waf.entities

import com.cloud.apim.otoroshi.extensions.waf.security.{SecurityDatastores, SecurityState}
import otoroshi.api.*
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.*
import otoroshi.security.IdGenerator
import otoroshi.storage.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

/**
 * A model asked what it makes of a detected attack pattern (OPS-8).
 *
 * `decision-model` and `llm-provider` name an entity of the LLM extension, called in process when that
 * extension is installed on the same Otoroshi. `decision-http` and `chat-http` are the same two
 * formats over HTTP, at `url`: a System One endpoint, or an OpenAI compatible chat completions one.
 *
 * `context` is what the people who run the gateway know and the traffic does not say: what the api is
 * for, who calls it in bulk, when a campaign runs.
 */
final case class ThreatAdvisor(
    location: EntityLocation = EntityLocation.default,
    id: String,
    name: String,
    description: String = "",
    tags: Seq[String] = Seq.empty,
    metadata: Map[String, String] = Map.empty,
    enabled: Boolean = true,
    kind: String = "decision-model",
    ref: String = "",
    url: String = "",
    token: String = "",
    model: String = "",
    context: String = "",
    threshold: Double = 0.5,
    timeoutMillis: Long = 20000L
) extends EntityLocationSupport {

  override def internalId: String               = id
  override def json: JsValue                    = ThreatAdvisor.format.writes(this)
  override def theName: String                  = name
  override def theDescription: String           = description
  override def theTags: Seq[String]             = tags
  override def theMetadata: Map[String, String] = metadata

  def timeout: FiniteDuration = timeoutMillis.millis
  def inProcess: Boolean      = kind == "decision-model" || kind == "llm-provider"
  def decides: Boolean        = kind == "decision-model" || kind == "decision-http"
}

object ThreatAdvisor {

  val kinds: Seq[String] = Seq("decision-model", "llm-provider", "decision-http", "chat-http")

  val format: Format[ThreatAdvisor] = new Format[ThreatAdvisor] {
    override def writes(o: ThreatAdvisor): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id"             -> o.id,
      "name"           -> o.name,
      "description"    -> o.description,
      "metadata"       -> o.metadata,
      "tags"           -> JsArray(o.tags.map(JsString.apply)),
      "enabled"        -> o.enabled,
      // not `kind`: the admin api of Otoroshi writes the kind of the entity there, over ours
      "type"           -> o.kind,
      "ref"            -> o.ref,
      "url"            -> o.url,
      "token"          -> o.token,
      "model"          -> o.model,
      "context"        -> o.context,
      "threshold"      -> o.threshold,
      "timeout_millis" -> o.timeoutMillis
    )

    override def reads(json: JsValue): JsResult[ThreatAdvisor] = Try {
      def text(name: String): String = json.select(name).asOpt[String].map(_.trim).getOrElse("")
      ThreatAdvisor(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = json.select("id").asString,
        name = json.select("name").asString,
        description = json.select("description").asOpt[String].getOrElse(""),
        metadata = json.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = json.select("tags").asOpt[Seq[String]].getOrElse(Seq.empty),
        enabled = json.select("enabled").asOpt[Boolean].getOrElse(true),
        kind = json.select("type").asOpt[String].map(_.trim.toLowerCase).filter(kinds.contains).getOrElse("decision-model"),
        ref = text("ref"),
        url = text("url"),
        token = text("token"),
        model = text("model"),
        context = text("context"),
        threshold = json.select("threshold").asOpt[Double].filter(t => t > 0.0 && t <= 1.0).getOrElse(0.5),
        timeoutMillis = json.select("timeout_millis").asOpt[Long].filter(_ > 0L).map(_.min(120000L)).getOrElse(20000L)
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def template(env: Env): ThreatAdvisor = ThreatAdvisor(
    id = IdGenerator.namedId("threat-advisor", env),
    name = "Threat advisor",
    description = "A decision model or an LLM asked for its opinion on a detected attack"
  )

  def resource(env: Env, datastores: SecurityDatastores, states: SecurityState): Resource = {
    Resource(
      "ThreatAdvisor",
      "threat-advisors",
      "threat-advisor",
      "waf.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[ThreatAdvisor](
        format = ThreatAdvisor.format,
        clazz = classOf[ThreatAdvisor],
        keyf = id => datastores.threatAdvisorDatastore.key(id),
        extractIdf = c => datastores.threatAdvisorDatastore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, _, _) => ThreatAdvisor.template(env).json,
        canRead = true, canCreate = true, canUpdate = true, canDelete = true, canBulk = true,
        stateAll = () => states.allThreatAdvisors(),
        stateOne = id => states.threatAdvisor(id),
        stateUpdate = values => states.updateThreatAdvisors(values)
      )
    )
  }
}

trait ThreatAdvisorDatastore extends BasicStore[ThreatAdvisor]

class KvThreatAdvisorDatastore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
    extends ThreatAdvisorDatastore
    with RedisLikeStore[ThreatAdvisor] {
  override def fmt: Format[ThreatAdvisor]              = ThreatAdvisor.format
  override def redisLike(using env: Env): RedisLike    = redisCli
  override def key(id: String): String                 = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:threatadvisors:$id"
  override def extractId(value: ThreatAdvisor): String = value.id
}
