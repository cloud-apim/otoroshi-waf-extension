package com.cloud.apim.otoroshi.extensions.waf.access

import otoroshi.actions.ApiActionContextCapable
import otoroshi.env.Env
import otoroshi.models.{BackOfficeUser, EntityKind, EntityLocationSupport}
import otoroshi.next.models.NgRoute

/**
 * What a caller may read of what the extension knows.
 *
 * Signing in to the backoffice says nothing of the tenants and the teams someone is in, and the state
 * of the extension is the one of the whole gateway: what it saw on a route is for who may read that
 * route, what it holds of an entity for who may read that entity, and the rest for a super admin.
 */
final class Reader private (val all: Boolean, readable: EntityLocationSupport => Boolean)(using env: Env) {

  def reads(entity: EntityLocationSupport): Boolean = all || readable(entity)

  private lazy val (mine, others): (Seq[NgRoute], Seq[NgRoute]) = env.proxyState.allRoutes().partition(reads)

  lazy val routeIds: Set[String] = mine.map(_.id).toSet

  /** The names an incident may give these routes, without the ones a route of someone else has too. */
  lazy val routeKeys: Set[String] = routeIds ++ (mine.map(_.name).toSet -- others.map(_.name))

  def readsRoute(id: Option[String]): Boolean = all || id.exists(routeIds.contains)

  /** What a list of routes to report on becomes: an empty one asks for every route, which is every one of these. */
  def narrow(asked: Set[String]): Set[String] =
    if (all) asked
    else {
      val ids = if (asked.isEmpty) routeIds else asked.intersect(routeIds)
      if (ids.isEmpty) Set(Reader.NoRoute) else ids
    }
}

object Reader {

  // the id of no route, where an empty list would mean all of them
  val NoRoute = "__no_route__"

  def of(user: Option[BackOfficeUser])(using env: Env): Reader =
    new Reader(
      user.exists(_.rights.superAdmin),
      entity =>
        user.exists { u =>
          val location = entity.location
          u.rights.canReadTenant(location.tenant) && u.rights.canReadTeams(location.tenant, location.teams) &&
          u.rights.canReadKinds(location.tenant, location.teams, EntityKind.of(entity))
        }
    )

  /** The caller of an admin api route, with the rights of its key or of the person it is made for. */
  def of(call: ApiActionContextCapable)(using env: Env): Reader = new Reader(call.userIsSuperAdmin, entity => call.canUserRead(entity))
}
