package com.cloud.apim.otoroshi.extensions.clevercloudreaper

import otoroshi.models.EntityLocation
import play.api.Configuration

import scala.jdk.CollectionConverters.*

/**
 * Which Clever Cloud apps the routes of each tenant can manage. The api token is shared by the whole
 * install: what it sees is split between the tenants here.
 *
 * A scope is a tenant (`acme`), a team of a tenant (`acme/team-a`), or `*` for every tenant. It holds
 * the owners (`orga_xxx`, `user_xxx`) and the apps (`app_xxx`) it gives, or `*` for everything.
 */
final case class AppScopes(scopes: Map[String, Set[String]] = AppScopes.default) {

  import AppScopes.Everything

  private def scope(key: String): Set[String] = scopes.getOrElse(key, Set.empty)

  // a route can be written by the members of any of its teams: it only gets what each of them has
  private def matches(location: EntityLocation)(f: Set[String] => Boolean): Boolean = {
    val tenant = location.tenant.value
    f(scope(Everything)) || f(scope(tenant)) ||
    (location.teams.nonEmpty && location.teams.forall(team => f(scope(s"$tenant/${team.value}"))))
  }

  private def names(values: Set[String], appId: String, ownerId: Option[String]): Boolean =
    values.contains(appId) || ownerId.exists(values.contains)

  /** `ownerId` is the owner Clever Cloud gives for the app, not the one a route says. */
  def allows(location: EntityLocation, appId: String, ownerId: Option[String]): Boolean =
    matches(location)(values => values.contains(Everything) || names(values, appId, ownerId))

  /** The app, or its owner, is written in a scope of the location: more than being let through by a `*`. */
  def grants(location: EntityLocation, appId: String, ownerId: Option[String]): Boolean =
    matches(location)(names(_, appId, ownerId))

  /** Whether the answer for this app depends on its owner. */
  def needsOwner(location: EntityLocation, appId: String): Boolean =
    !allows(location, appId, None) && matches(location)(_.exists(value => value == appId || !value.startsWith("app_")))
}

object AppScopes {

  val Everything = "*"

  // an install without organizations of its own has nothing to configure
  val default: Map[String, Set[String]] = Map("default" -> Set(Everything))

  private def clean(values: Iterable[String]): Set[String] = values.map(_.trim).filter(_.nonEmpty).toSet

  /** `acme=orga_1,app_2;acme/team-a=orga_3`: the same thing as an object, for an environment variable. */
  def parse(value: String): Map[String, Set[String]] =
    value
      .split(";")
      .toSeq
      .map(_.trim)
      .filter(_.contains("="))
      .map { entry =>
        val index = entry.indexOf("=")
        entry.take(index).trim -> clean(entry.drop(index + 1).split(","))
      }
      .filter(_._1.nonEmpty)
      .toMap

  /** The scopes of the configuration, on top of the default ones: a scope is replaced by naming it. */
  def from(configuration: Configuration, path: String): AppScopes = {
    val config     = configuration.underlying
    val configured =
      if (!config.hasPath(path)) Map.empty[String, Set[String]]
      else
        config.getValue(path).unwrapped() match {
          case value: String              => parse(value)
          case values: java.util.Map[?, ?] =>
            values.asScala.map {
              case (key, list: java.util.List[?]) => key.toString.trim -> clean(list.asScala.map(_.toString))
              case (key, value)                   => key.toString.trim -> clean(String.valueOf(value).split(","))
            }.toMap
          case _                          => Map.empty[String, Set[String]]
        }
    AppScopes(default ++ configured)
  }
}
