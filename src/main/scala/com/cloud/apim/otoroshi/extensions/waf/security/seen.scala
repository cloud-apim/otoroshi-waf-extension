package com.cloud.apim.otoroshi.extensions.waf.security

import play.api.libs.json.*

/**
 * What may be said of a caller to someone who reads some of the routes only.
 *
 * Incidents and bans are about callers and not about routes: what they did on these routes is shown,
 * and of what they did elsewhere only how much.
 */
object SeenOnRoutes {

  def onRoutes(timeline: Seq[IncidentEvent], ids: Set[String]): Seq[IncidentEvent] =
    timeline.filter(_.routeId.exists(ids.contains))

  /** `keys` are the names and the ids of the routes, since an incident lists its routes by name. */
  def touches(incident: Incident, ids: Set[String], keys: Set[String]): Boolean =
    onRoutes(incident.timeline, ids).nonEmpty || incident.routes.exists(keys.contains)

  /** A timeline narrowed to these routes, with how much of it happened elsewhere. */
  def narrowed(timeline: Seq[IncidentEvent], ids: Set[String]): JsObject = {
    val mine = onRoutes(timeline, ids)
    Json.obj("timeline" -> JsArray(mine.map(_.json)), "timeline_elsewhere" -> (timeline.size - mine.size))
  }

  def banJson(ban: BanEntry, ids: Set[String]): JsObject =
    ban.json.as[JsObject] ++ narrowed(ban.timeline, ids)

  def incidentJson(view: IncidentView, ids: Set[String], keys: Set[String]): JsObject = {
    val mine = onRoutes(view.incident.timeline, ids)
    view.json.as[JsObject] ++ narrowed(view.incident.timeline, ids) ++ Json.obj(
      "routes"       -> view.incident.routes.filter(keys.contains).toSeq.sorted,
      // the latest thing seen on these routes rather than on someone else's
      "last_message" -> mine.headOption.map(_.message).getOrElse[String](""),
      "ban"          -> Json.toJson(view.ban.map(b => banJson(b, ids)))
    )
  }
}
