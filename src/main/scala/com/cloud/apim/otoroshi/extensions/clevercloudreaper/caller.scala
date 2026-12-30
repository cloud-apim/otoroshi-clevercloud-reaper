package com.cloud.apim.otoroshi.extensions.clevercloudreaper

import otoroshi.actions.ApiActionContext
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Alerts, Audit}
import otoroshi.models.{ApiKey, BackOfficeUser, EntityKind}
import otoroshi.next.models.NgRoute
import otoroshi.utils.JsonValidator
import otoroshi.utils.controllers.GenericAlert
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{Request, RequestHeader}

/**
 * Who asks something to the reaper, from the console or from the admin api. `user` is none for an
 * apikey of the admin api that has no rights of its own: nothing limits it.
 */
final case class Caller(
    user: Option[BackOfficeUser],
    apikey: Option[ApiKey],
    profile: Option[JsValue],
    name: String,
    request: RequestHeader
)(using env: Env) {

  def superAdmin: Boolean = user.forall(_.rights.superAdmin)

  def canRead(route: NgRoute): Boolean = user.forall { u =>
    val location = route.location
    u.rights.canReadTenant(location.tenant) && u.rights.canReadTeams(location.tenant, location.teams) && RouteKind.canRead(u, route)
  }

  def canWrite(route: NgRoute): Boolean = user.forall { u =>
    val location = route.location
    u.rights.canWriteTenant(location.tenant) && u.rights.canWriteTeams(location.tenant, location.teams) && RouteKind.canWrite(u, route)
  }

  /** What the validators of the instance, and the ones of the user, say of a route: the admin api runs the same. */
  def refusal(route: NgRoute): Option[String] = user.flatMap { u =>
    def of(all: Map[String, Seq[JsonValidator]]): Seq[JsonValidator] = all.getOrElse("all", Seq.empty) ++ all.getOrElse("route", Seq.empty)
    val json   = route.json
    val failed = (of(env.adminEntityValidators) ++ of(u.adminEntityValidators)).filterNot(_.validate(json))
    if (failed.isEmpty) None
    else Some(failed.flatMap(_.error)).filter(_.nonEmpty).map(_.mkString(". ")).orElse(Some("entity validation failed"))
  }

  /** The audit event the admin api sends for a change, and its alert. */
  def audit(action: String, message: String, metadata: JsValue, alert: Option[String] = None): Unit = {
    val from  = request.theIpAddress
    val ua    = request.theUserAgent
    val event = AdminApiEvent(env.snowflakeGenerator.nextIdStr(), env.env, apikey, profile, action, message, from, ua, metadata)
    Audit.send(event)
    alert.foreach { alertName =>
      val by = profile.orElse(apikey.map(_.toJson)).getOrElse(JsNull)
      Alerts.send(GenericAlert(env.snowflakeGenerator.nextIdStr(), env.env, by, alertName, event, from, ua))
    }
  }
}

object Caller {

  def console(user: BackOfficeUser, request: RequestHeader)(using env: Env): Caller = {
    val profile = user.profile.asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj("name" -> user.name, "email" -> user.email)
    Caller(user.some, None, profile.some, user.email, request)
  }

  /** None when the admin api would not let the caller in: the user it says it calls for cannot be trusted. */
  def api(apikey: ApiKey, request: RequestHeader)(using env: Env): Option[Caller] = {
    val ctx = ApiActionContext(apikey, Request(request, ()))
    ctx.backOfficeUser.toOption.map { user =>
      val name = user.filter(_ => request.headers.get("Otoroshi-BackOffice-User").isDefined).map(_.email)
      Caller(user, apikey.some, ctx.user, name.getOrElse(s"apikey ${apikey.clientName}"), request)
    }
  }
}

/** Some rights are limited to kinds of entities, since otoroshi 18.1: there is nothing to check before. */
private object RouteKind {

  private lazy val kinds = Seq(EntityKind("proxy.otoroshi.io", "routes"))

  private def orBefore181(f: => Boolean): Boolean =
    try f
    catch { case _: LinkageError => true }

  def canRead(user: BackOfficeUser, route: NgRoute)(using env: Env): Boolean =
    orBefore181(user.rights.canReadKinds(route.location.tenant, route.location.teams, kinds))

  def canWrite(user: BackOfficeUser, route: NgRoute)(using env: Env): Boolean =
    orBefore181(user.rights.canWriteKinds(route.location.tenant, route.location.teams, kinds))
}
