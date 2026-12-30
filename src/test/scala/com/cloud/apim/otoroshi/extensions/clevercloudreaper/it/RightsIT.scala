package com.cloud.apim.otoroshi.extensions.clevercloudreaper.it

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.AdminExtensionRouter
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.utils.JsonPathValidator
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.clevercloudreaper.{CleverCloudReaper, CleverCloudReaperExtension}
import play.api.libs.json.*
import play.api.libs.typedmap.TypedMap
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.{WSAuthScheme, WSResponse}
import play.api.mvc.Headers
import play.api.mvc.request.{RemoteConnection, RequestFactory, RequestTarget}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

/** What the tenant of a route, an apikey of the admin api and a user of the console can do, on a real gateway. */
class RightsIT extends munit.FunSuite {

  override val munitTimeout: Duration = 5.minutes

  private val appId = "app_0f4c2b0e-1a2b-4c3d-8e9f-0123456789ab"
  private val base  = "/api/extensions/cloud-apim/extensions/clevercloud-reaper"

  private given system: ActorSystem = ActorSystem("fake-clever-rights")
  private given ExecutionContext    = system.dispatcher

  private lazy val clever  = new FakeClever(appId)
  // the owner of the app is orga_test
  private lazy val gateway = new Gateway(clever.apiUrl, """tenants { partner = ["orga_test"], acme = ["orga_other"] }""")

  private given env: Env = gateway.instance.env
  private def ext        = env.adminExtensions.extension[CleverCloudReaperExtension].get

  private def plugin(grace: Long): NgPluginInstance = NgPluginInstance(
    plugin = s"cp:${classOf[CleverCloudReaper].getName}",
    config = NgPluginInstanceConfig(Json.obj("app_id" -> appId, "grace_period" -> grace, "fail_timeout" -> 30, "ready_delay" -> 0))
  )

  private def in(tenant: String): EntityLocation = EntityLocation(TenantId(tenant), Seq(TeamId("default")))

  private lazy val acme: NgRoute    = gateway.createRoute("acme", clever.backendPort, Seq(plugin(1L)), in("acme"))
  private lazy val partner: NgRoute = gateway.createRoute("partner", clever.backendPort, Seq(plugin(3600L)), in("partner"))

  override def beforeAll(): Unit = {
    gateway.waitUntilHealthy()
    Seq("acme", "partner", "default").foreach(createApikey)
  }

  override def afterAll(): Unit = {
    gateway.stop()
    clever.stop()
    system.terminate()
    ()
  }

  private def createApikey(tenant: String): Unit = {
    val rights = Json.stringify(Json.arr(Json.obj("tenant" -> s"$tenant:rw", "teams" -> Json.arr("*:rw"))))
    val key    = Json.obj(
      "clientId"           -> s"key-$tenant",
      "clientSecret"       -> "secret",
      "clientName"         -> s"key of $tenant",
      "authorizedEntities" -> Json.arr(s"group_${env.backOfficeGroupId}"),
      "enabled"            -> true,
      "metadata"           -> Json.obj("otoroshi-access-rights" -> rights)
    )
    val res    = gateway.await(gateway.admin("/api/apikeys").post(Json.stringify(key)))
    assert(res.status < 300, res.body)
    Thread.sleep(1000L)
  }

  private def as(tenant: String, method: String, path: String, body: String = ""): WSResponse = {
    val req = gateway
      .admin(s"$base$path")
      .withAuth(s"key-$tenant", "secret", WSAuthScheme.BASIC)
      .withMethod(method)
    gateway.await(if (body.isEmpty) req.execute() else req.withBody(body).execute())
  }

  private def user(tenant: String, validators: Map[String, Seq[otoroshi.utils.JsonValidator]] = Map.empty): BackOfficeUser = BackOfficeUser(
    randomId = "user",
    name = "Bob",
    email = "bob@oto.tools",
    profile = Json.obj("name" -> "Bob"),
    authConfigId = "none",
    simpleLogin = true,
    tags = Seq.empty,
    metadata = Map.empty,
    rights = UserRights.varargs(UserRight(TenantAccess(s"$tenant:rw"), Seq(TeamAccess("*:rw")))),
    adminEntityValidators = validators
  )

  private lazy val console = new AdminExtensionRouter(ext.backofficeAuthRoutes())

  // what the backoffice does once the session of the user is checked
  private def console(user: BackOfficeUser, method: String, path: String, body: JsValue = Json.obj()): (Int, JsValue) = {
    val uri     = s"${CleverCloudReaperExtension.boPath}$path"
    val request = RequestFactory.plain.createRequestHeader(
      RemoteConnection("127.0.0.1", secure = false, clientCertificateChain = None),
      method,
      RequestTarget(uri, uri, Map.empty),
      "HTTP/1.1",
      Headers("Host" -> "otoroshi.oto.tools", "User-Agent" -> "tests"),
      TypedMap.empty
    )
    val route   = console.find(request).get
    val payload = Source.single(ByteString(Json.stringify(body)))
    val result  = gateway.await(route.adminRoute.handle(route, request, Some(user), Some(payload)))
    val content = gateway.await(result.body.consumeData(using env.otoroshiMaterializer))
    (result.header.status, Json.parse(content.utf8String))
  }

  private def audits(action: String): Seq[JsValue] = {
    Thread.sleep(500L)
    gateway
      .await(env.datastores.auditDataStore.findAllRaw())
      .map(bs => Json.parse(bs.utf8String))
      .filter(e => (e \ "action").asOpt[String].contains(action))
  }

  private def eventually(what: String, timeout: FiniteDuration = 30.seconds)(check: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!check) {
      if (System.currentTimeMillis() > deadline) fail(s"timed out waiting for: $what")
      Thread.sleep(250L)
    }
  }

  private def state(): Option[JsObject] = {
    val res = gateway.await(gateway.admin(s"$base/apps/$appId").get())
    if (res.status == 200) Some(res.json.as[JsObject]) else None
  }

  test("a route whose tenant is not given the app does not manage it, and is served as usual") {
    acme
    // several runs of the job, with a grace period of a second
    Thread.sleep(4000L)
    assertEquals(state(), None)
    assertEquals(clever.stops.get(), 0)
    assertEquals(gateway.call(acme).status, 200)
  }

  test("a tenant given the owner of the app manages it, with the settings of its own routes only") {
    partner
    eventually("the app to be managed")(state().flatMap(s => (s \ "status").asOpt[String]).contains("Up"))
    Thread.sleep(3000L)
    val current = state().get
    assertEquals((current \ "routes").as[Seq[String]], Seq(partner.id))
    assertEquals((current \ "grace_period").as[Long], 3600000L)
    assertEquals(clever.stops.get(), 0)
  }

  test("an apikey of the admin api only sees and changes the apps of its routes") {
    assertEquals(as("partner", "GET", "/apps").json.as[JsArray].value.size, 1)
    assertEquals(as("partner", "GET", s"/apps/$appId").status, 200)
    Seq("acme", "default").foreach { tenant =>
      assertEquals(as(tenant, "GET", "/apps").json, Json.arr(): JsValue)
      assertEquals(as(tenant, "GET", s"/apps/$appId").status, 403)
      assertEquals(as(tenant, "GET", s"/apps/$appId/history").status, 403)
      assertEquals(as(tenant, "GET", s"/apps/$appId/savings").status, 403)
      assertEquals(as(tenant, "POST", s"/apps/$appId/_wake").status, 403)
      assertEquals(as(tenant, "POST", s"/apps/$appId/_reap").status, 403)
      assertEquals(as(tenant, "POST", s"/apps/$appId/_reset").status, 403)
      assertEquals((as(tenant, "GET", "/savings").json \ "apps_with_cost").as[Int], 0)
    }
    assertEquals(clever.stops.get(), 0)
  }

  test("the last accesses are only pushed by the cluster, and never ahead of the present") {
    val future = System.currentTimeMillis() + 10L * 365L * 24L * 3600L * 1000L
    val body   = Json.stringify(Json.obj(appId -> future))
    assertEquals(as("partner", "PUT", "/cluster/access", body).status, 403)
    val pushed = gateway.await(gateway.admin(s"$base/cluster/access").put(body))
    assertEquals(pushed.status, 200, pushed.body)
    assert((state().get \ "last_access").as[Long] <= System.currentTimeMillis())
  }

  test("the console shows and gives the apps of the routes the user can read and write") {
    val (_, all) = console(user("*"), "GET", "/clever/apps")
    assertEquals(all.as[JsArray].value.size, 1)
    assertEquals(console(user("partner"), "GET", "/clever/apps")._2.as[JsArray].value.size, 1)
    assertEquals(console(user("acme"), "GET", "/clever/apps")._2, Json.arr(): JsValue)

    assertEquals((console(user("partner"), "GET", "/overview")._2 \ "apps").as[Int], 1)
    val (_, overview) = console(user("acme"), "GET", "/overview")
    assertEquals((overview \ "apps").as[Int], 0)
    assertEquals((overview \ "api_url").toOption, None)
    assert((console(user("*"), "GET", "/overview")._2 \ "api_url").toOption.isDefined)

    assertEquals(console(user("acme"), "GET", s"/routes/${partner.id}")._1, 403)
    val (_, mine) = console(user("acme"), "GET", s"/routes/${acme.id}")
    assertEquals((mine \ "reaper" \ "allowed").as[Boolean], false)
    assertEquals((mine \ "state").as[JsValue], JsNull: JsValue)
    assertEquals((mine \ "siblings").as[JsArray], Json.arr())
    assertEquals(console(user("acme"), "PUT", "/settings", Json.obj("kill_switch" -> true))._1, 403)
  }

  test("a route is changed with the checks and the audit event of the admin api") {
    val path             = s"/routes/${partner.id}/config"
    val (refused, _)     = console(user("acme"), "PUT", s"/routes/${acme.id}/config", Json.obj("grace_period" -> 5))
    assertEquals(refused, 400)
    val validator        = JsonPathValidator("$.name", JsString("another name"), Some("bad name"))
    val (invalid, error) = console(user("partner", Map("route" -> Seq(validator))), "PUT", path, Json.obj("grace_period" -> 7200))
    assertEquals(invalid, 400)
    assertEquals((error \ "error").as[String], "bad name")
    assertEquals(audits("UPDATE_ROUTE").count(e => (e \ "user" \ "email").asOpt[String].contains("bob@oto.tools")), 0)

    val (changed, row)   = console(user("partner"), "PUT", path, Json.obj("grace_period" -> 7200))
    assertEquals(changed, 200, row.toString)
    assertEquals((row \ "reaper" \ "config" \ "grace_period").as[Long], 7200L)
    val events           = audits("UPDATE_ROUTE").filter(e => (e \ "user" \ "email").asOpt[String].contains("bob@oto.tools"))
    assertEquals(events.size, 1)
    assertEquals((events.head \ "metadata" \ "id").as[String], partner.id)
  }

  test("the actions on the apps and the kill switch leave an audit event") {
    eventually("the app to be up")(state().flatMap(s => (s \ "status").asOpt[String]).contains("Up"))
    val reaped = as("partner", "POST", s"/apps/$appId/_reap")
    assertEquals(reaped.status, 200, reaped.body)
    assertEquals((audits("REAP_CLEVERCLOUD_REAPER_APP").head \ "metadata" \ "app_id").as[String], appId)
    eventually("the app to sleep")(state().flatMap(s => (s \ "status").asOpt[String]).contains("Down"))
    assertEquals(console(user("partner"), "POST", s"/apps/$appId/_wake")._1, 200)
    val wakes  = audits("WAKE_CLEVERCLOUD_REAPER_APP")
    assertEquals(wakes.size, 1)
    assertEquals((wakes.head \ "user" \ "email").as[String], "bob@oto.tools")
    assertEquals((wakes.head \ "metadata" \ "source").as[String], "manual")

    assertEquals(console(user("*"), "PUT", "/settings", Json.obj("kill_switch" -> true))._1, 200)
    assertEquals((audits("UPDATE_CLEVERCLOUD_REAPER_SETTINGS").head \ "metadata" \ "kill_switch").as[Boolean], true)
  }
}
