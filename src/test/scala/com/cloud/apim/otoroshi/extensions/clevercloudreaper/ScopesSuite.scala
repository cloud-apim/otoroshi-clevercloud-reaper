package com.cloud.apim.otoroshi.extensions.clevercloudreaper

import com.typesafe.config.ConfigFactory
import otoroshi.models.{EntityLocation, TeamId, TenantId}
import play.api.Configuration
import play.api.libs.json.Json

class ScopesSuite extends munit.FunSuite {

  private def at(tenant: String, teams: String*): EntityLocation = EntityLocation(TenantId(tenant), teams.map(TeamId.apply))

  private def read(conf: String): AppScopes =
    AppScopes.from(Configuration(ConfigFactory.parseString(conf).withFallback(ConfigFactory.load().getConfig(root)).resolve()), "tenants")

  private val root = "otoroshi.admin-extensions.configurations.cloud-apim_extensions_clevercloudreaper"

  test("without any setting, the default tenant manages every app and the others none") {
    val scopes = read("")
    assertEquals(scopes, AppScopes())
    assert(scopes.allows(at("default", "default"), "app_1", None))
    assert(!scopes.allows(at("acme", "default"), "app_1", Some("orga_1")))
    assert(!scopes.needsOwner(at("acme", "default"), "app_1"))
  }

  test("a tenant manages the owners and the apps it is given") {
    val scopes = read("""tenants { acme = ["orga_1", "app_9"] }""")
    val acme   = at("acme", "default")
    assert(scopes.allows(acme, "app_1", Some("orga_1")))
    assert(scopes.allows(acme, "app_9", None))
    assert(!scopes.allows(acme, "app_2", Some("orga_2")))
    // nobody knows whose app it is yet
    assert(!scopes.allows(acme, "app_1", None))
    assert(scopes.needsOwner(acme, "app_1"))
    assert(!scopes.needsOwner(acme, "app_9"))
    // the default tenant is still there, unless it is said otherwise
    assert(scopes.allows(at("default", "default"), "app_1", None))
    assert(!read("""tenants { default = [] }""").allows(at("default", "default"), "app_1", Some("orga_1")))
  }

  test("a route gets what each of its teams is given") {
    val scopes = read("""tenants { "acme/a" = ["orga_1"], "acme/b" = ["orga_1", "orga_2"] }""")
    assert(scopes.allows(at("acme", "a"), "app_1", Some("orga_1")))
    assert(scopes.allows(at("acme", "a", "b"), "app_1", Some("orga_1")))
    assert(scopes.allows(at("acme", "b"), "app_2", Some("orga_2")))
    assert(!scopes.allows(at("acme", "a", "b"), "app_2", Some("orga_2")))
    assert(!scopes.allows(at("acme"), "app_1", Some("orga_1")))
    assert(!scopes.allows(at("other", "a"), "app_1", Some("orga_1")))
  }

  test("every tenant gets what is given to '*', and only what is written is granted by name") {
    val scopes = read("""tenants { "*" = ["app_shared"] }""")
    assert(scopes.allows(at("acme", "a"), "app_shared", None))
    assert(scopes.grants(at("acme", "a"), "app_shared", None))
    assert(!scopes.grants(at("default", "default"), "app_1", Some("orga_1")))
  }

  test("the scopes can be a string, for an environment variable") {
    val scopes = read("""tenants = "acme=orga_1, app_2; acme/team-a=orga_3;;bad" """)
    assertEquals(
      scopes.scopes,
      Map("default" -> Set("*"), "acme" -> Set("orga_1", "app_2"), "acme/team-a" -> Set("orga_3"))
    )
    assertEquals(read("""tenants = "default=orga_1" """).scopes, Map("default" -> Set("orga_1")))
  }

  test("the ids of a route are ids, not paths") {
    def config(id: String) = CleverCloudReaperConfig.format.reads(Json.obj("app_id" -> id, "owner_id" -> id)).get
    assertEquals(config(" app_1 ").appId, Some("app_1"))
    assertEquals(config("app_1/../app_2").appId, None)
    assertEquals(config("orga_1?x=y").ownerId, None)
  }

  test("a last access is never ahead of the present, and one that was stored ahead is forgotten") {
    val now  = 1000000000L
    val year = 365L * 24L * 3600L * 1000L
    assertEquals(AccessDates.latest(now - 10L, Some(now - 20L), now), now - 10L)
    assertEquals(AccessDates.latest(now - 20L, Some(now - 10L), now), now - 10L)
    assertEquals(AccessDates.latest(now + year, None, now), now)
    assertEquals(AccessDates.latest(now - 10L, Some(now + year), now), now - 10L)
    assertEquals(AccessDates.stored(Some(now + year), now), None)
    // the clock of another node, a little ahead
    assertEquals(AccessDates.stored(Some(now + 500L), now), Some(now))
  }
}
