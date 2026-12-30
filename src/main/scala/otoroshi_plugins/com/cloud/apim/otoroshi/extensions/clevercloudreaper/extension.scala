package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.clevercloudreaper

import com.cloud.apim.otoroshi.extensions.clevercloudreaper.*
import org.apache.pekko.actor.Cancellable
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Source, StreamConverters}
import org.apache.pekko.util.ByteString
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.models.EntityLocationSupport
import otoroshi.next.extensions.*
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

object CleverCloudReaperExtension {
  val extensionId: AdminExtensionId = AdminExtensionId("cloud-apim.extensions.CleverCloudReaper")
  val pluginId: String              = s"cp:${classOf[CleverCloudReaper].getName}"
  val boPath: String                = "/extensions/cloud-apim/extensions/clevercloud-reaper"
  val apiPath: String               = "/api/extensions/cloud-apim/extensions/clevercloud-reaper"
  val assetsPath: String            = "/extensions/assets/cloud-apim/extensions/clevercloud-reaper"
}

class CleverCloudReaperExtension(val env: Env) extends AdminExtension {

  import CleverCloudReaperExtension.*

  private val logger = Logger("cloud-apim-clevercloud-reaper-extension")

  override def id: AdminExtensionId     = extensionId
  override def name: String             = "Cloud APIM - Clever Cloud Reaper"
  override def description: Option[String] =
    "Puts the Clever Cloud apps that get no traffic to sleep, and wakes them up on the next request".some
  override def enabled: Boolean         = env.isDev || configuration.getOptional[Boolean]("enabled").getOrElse(false)

  lazy val conf: ReaperConfiguration = ReaperConfiguration.from(configuration)
  lazy val api: CleverCloudApi       = new CleverCloudApi(env, conf.apiUrl, conf.apiToken, conf.apiTimeout)
  lazy val store: ReaperStore        = new ReaperStore(env, s"${env.storageRoot}:extensions:${id.cleanup}")
  lazy val memory: ReaperMemory      = new ReaperMemory()
  lazy val tracker: AccessTracker    = new AccessTracker()
  lazy val savings: ReaperSavings    = new ReaperSavings(env, conf, api, store, memory)
  lazy val engine: ReaperEngine      = new ReaperEngine(env, conf, api, store, memory, savings)
  lazy val waiters: ReaperWaiters    = new ReaperWaiters(env, currentStatus, requestWake)

  private val flushTask = new AtomicReference[Cancellable]()
  // the apps of each owner with their vhosts, to guess the app behind a route: slow to list, so cached
  private val cleverAppsCache = new AtomicReference[(Long, Seq[CleverApp])]((0L, Seq.empty))
  // wakes asked from this node, so a burst of requests asks only once
  private val lastWakes = new scala.collection.concurrent.TrieMap[String, (Long, Long)]()
  // costs and savings change at most once per sleep: synced less often than the states
  private val lastSavingsSync = new java.util.concurrent.atomic.AtomicLong(0L)

  private given ec: ExecutionContext = env.otoroshiExecutionContext
  private given mat: Materializer    = env.otoroshiMaterializer
  private given Env                  = env

  private def isWorker: Boolean = env.clusterConfig.mode.isWorker

  // what a worker says when it asks for a wake up because of a request
  private val trafficSource = "traffic"

  override def start(): Unit = {
    logger.info("the 'Cloud APIM - Clever Cloud Reaper' extension is enabled !")
    // workers never call clever cloud: only the leaders need the token
    if (!api.configured && !isWorker) logger.warn("no clever cloud api token configured (CLEVER_CLOUD_API_TOKEN): the reaper will not do anything")
    if (conf.dryRun) logger.warn("the clevercloud reaper runs in dry-run mode: no app will be put to sleep")
    flushTask.set(env.otoroshiScheduler.scheduleWithFixedDelay(conf.accessFlushInterval, conf.accessFlushInterval)(() => flushAccess()))
  }

  override def stop(): Unit = {
    Option(flushTask.get()).foreach(_.cancel())
    Try(scala.concurrent.Await.result(flushAccess(), 5.seconds))
  }

  override def syncStates(): Future[Unit] =
    for {
      states   <- store.allStates()
      accesses <- store.allAccess()
      settings <- store.settings()
      _        <- syncSavings()
    } yield {
      memory.replaceStates(states)
      memory.mergeAccess(accesses)
      memory.settings = settings
    }

  private def syncSavings(): Future[Unit] = {
    val now = System.currentTimeMillis()
    val due = savings.enabled && now - lastSavingsSync.get() > 30000L && lastSavingsSync.compareAndSet(lastSavingsSync.get(), now)
    if (!due) Future.unit
    else
      for {
        costs <- store.allCosts()
        saved <- store.allSavings()
      } yield {
        memory.replaceCosts(costs)
        memory.replaceSavings(saved)
      }
  }

  // access tracking: each node pushes what it saw, the leaders keep the latest per app

  def flushAccess(): Future[Unit] = {
    val accesses = tracker.drain()
    if (accesses.isEmpty) Future.unit
    else if (isWorker) {
      LeaderClient.call(env, "PUT", s"$apiPath/cluster/access", Some(Json.toJson(accesses))).map {
        case Right(_)  => ()
        case Left(err) =>
          tracker.restore(accesses)
          logger.warn(s"could not push the last accesses to the leader: $err")
      }
    } else {
      store
        .recordAccess(accesses)
        .map(memory.mergeAccess)
        .recover { case e: Throwable =>
          tracker.restore(accesses)
          logger.error("could not record the last accesses", e)
        }
    }
  }

  // wake ups and statuses, from wherever the request lands

  def requestWake(appId: String): Unit = {
    val now     = System.currentTimeMillis()
    // once per sleep: an app put back to sleep right after a wake up is a new sleep, asked again at once
    val episode = memory.state(appId).map(_.lastStatusUpdate).getOrElse(0L)
    val due     = lastWakes.get(appId) match {
      case None                                                      => lastWakes.putIfAbsent(appId, (episode, now)).isEmpty
      case Some(last @ (lastEpisode, at)) if lastEpisode != episode || now - at > 10000L =>
        lastWakes.replace(appId, last, (episode, now))
      case Some(_)                                                   => false
    }
    if (due) {
      val asked =
        if (isWorker) LeaderClient.call(env, "POST", s"$apiPath/apps/$appId/_wake?source=$trafficSource").map(_.left.map(e => new RuntimeException(e)))
        else engine.wake(appId).map(Right(_))
      asked
        .map {
          case Left(err) => logger.warn(s"could not ask for the wake up of $appId: ${err.getMessage}")
          case Right(_)  => ()
        }
        .recover { case e: Throwable => logger.error(s"could not wake $appId up", e) }
    }
  }

  def currentStatus(appId: String): Future[Option[ReaperStatus]] =
    if (isWorker) {
      LeaderClient.call(env, "GET", s"$apiPath/apps/$appId").map {
        case Right(json) => json.select("status").asOpt[ReaperStatus]
        case Left(_)     => memory.status(appId)
      }
    } else memory.status(appId).vfuture

  // the waiting page

  private def getResourceCode(path: String): String =
    env.environment
      .resourceAsStream(path)
      .map(stream => StreamConverters.fromInputStream(() => stream).runFold(ByteString.empty)(_ ++ _).awaitf(10.seconds).utf8String)
      .getOrElse(s"'resource $path not found !'")

  lazy val defaultWaitingPage: String = getResourceCode("cloudapim/extensions/clevercloudreaper/waiting.html")
  private lazy val pageCode: String   = getResourceCode("cloudapim/extensions/clevercloudreaper/ReaperPage.js")
  private lazy val iconCode: String   = getResourceCode("cloudapim/extensions/clevercloudreaper/icon.svg")

  def waitingPageTemplate(config: CleverCloudReaperConfig): String = config.waitingPage.getOrElse(defaultWaitingPage)

  // clever cloud apps, for the selects of the ui and to guess the app behind a route

  def cleverApps(force: Boolean = false): Future[Either[CleverError, Seq[CleverApp]]] = {
    val (at, cached) = cleverAppsCache.get()
    if (!force && System.currentTimeMillis() - at < 60000L && cached.nonEmpty) Right(cached).vfuture
    else
      api.summary().flatMap {
        case Left(err)  => Left(err).vfuture
        case Right(all) =>
          val owners = all.groupBy(_.ownerId).toSeq
          Future
            .sequence(owners.map { case (ownerId, apps) =>
              api.applications(ownerId, apps.headOption.flatMap(_.ownerName)).map(_.getOrElse(apps))
            })
            .map { perOwner =>
              val apps = perOwner.flatten.sortBy(a => (a.ownerName.getOrElse(a.ownerId), a.name.toLowerCase))
              engine.learnOwners(apps)
              cleverAppsCache.set((System.currentTimeMillis(), apps))
              Right(apps)
            }
      }
  }

  private def cachedVhosts: Map[String, String] =
    cleverAppsCache.get()._2.flatMap(a => a.vhosts.map(v => CleverAppIds.host(v) -> a.id)).toMap

  def detectApp(route: NgRoute): Option[String] =
    CleverAppIds.fromRoute(route).orElse(CleverAppIds.fromVhosts(route, cachedVhosts))

  // admin api: the cluster plumbing, and the same actions as the ui for automation. the rights are the ones of the
  // apikey, or of the user it calls for

  private type ApiRoute     = AdminExtensionAdminApiRoute
  private type ConsoleRoute = AdminExtensionBackofficeAuthRoute
  private type Body         = Option[Source[ByteString, ?]]

  private def apiRoute(method: String, path: String, wantsBody: Boolean = false)(
      handle: (AdminExtensionRouterContext[ApiRoute], Caller, Body) => Future[Result]
  ): ApiRoute =
    AdminExtensionAdminApiRoute(
      method,
      s"$apiPath$path",
      wantsBody = wantsBody,
      (ctx, req, key, body) => Caller.api(key, req).map(caller => handle(ctx, caller, body)).getOrElse(forbidden)
    )

  override def adminApiRoutes(): Seq[AdminExtensionAdminApiRoute] = Seq(
    apiRoute("PUT", "/cluster/access", wantsBody = true)((_, caller, body) => withSuperAdmin(caller)(handleAccessPush(body))),
    apiRoute("GET", "/apps")((_, caller, _) => handleApps(caller)),
    apiRoute("GET", "/apps/:appId")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = false)(handleApp)),
    apiRoute("GET", "/apps/:appId/history")((ctx, caller, _) =>
      withAppRights(caller, ctx.named("appId"), write = false)(id => handleHistory(id, caller.request))
    ),
    apiRoute("GET", "/apps/:appId/savings")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = false)(handleAppSavings)),
    apiRoute("GET", "/savings")((_, caller, _) => handleSavings(caller)),
    apiRoute("POST", "/apps/:appId/_wake")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = true)(handleWake(_, caller))),
    apiRoute("POST", "/apps/:appId/_reap")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = true)(handleReap(_, caller))),
    apiRoute("POST", "/apps/:appId/_reset")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = true)(handleReset(_, caller)))
  )

  // backoffice: what the ui page calls

  private def consoleRoute(method: String, path: String, wantsBody: Boolean = false)(
      handle: (AdminExtensionRouterContext[ConsoleRoute], Caller, Body) => Future[Result]
  ): ConsoleRoute =
    AdminExtensionBackofficeAuthRoute(
      method,
      s"$boPath$path",
      wantsBody = wantsBody,
      (ctx, req, user, body) =>
        user match {
          case None                                       => Results.Unauthorized(Json.obj("error" -> "not logged in")).vfuture
          // the admin api refuses the changes in this mode, the console does too
          case Some(_) if method != "GET" && apiReadOnly  => Results.Forbidden(Json.obj("error" -> "the admin api is read only")).vfuture
          case Some(u)                                    => handle(ctx, Caller.console(u, req), body)
        }
    )

  private def apiReadOnly: Boolean = env.datastores.globalConfigDataStore.latest().apiReadOnly

  override def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    consoleRoute("GET", "/overview")((_, caller, _) => handleOverview(caller)),
    consoleRoute("GET", "/routes")((_, caller, _) => handleRoutes(caller)),
    consoleRoute("GET", "/routes/:routeId")((ctx, caller, _) => handleRoute(ctx.named("routeId"), caller)),
    consoleRoute("GET", "/routes/:routeId/detect")((ctx, caller, _) => handleDetect(ctx.named("routeId"), caller)),
    consoleRoute("POST", "/routes/:routeId/_enable", wantsBody = true)((ctx, caller, body) => handleEnable(ctx.named("routeId"), body, caller)),
    consoleRoute("POST", "/routes/:routeId/_disable")((ctx, caller, _) => handleDisable(ctx.named("routeId"), caller)),
    consoleRoute("PUT", "/routes/:routeId/config", wantsBody = true)((ctx, caller, body) => handleConfig(ctx.named("routeId"), body, caller)),
    consoleRoute("GET", "/apps/:appId/history")((ctx, caller, _) =>
      withAppRights(caller, ctx.named("appId"), write = false)(id => handleHistory(id, caller.request))
    ),
    consoleRoute("GET", "/apps/:appId/savings")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = false)(handleAppSavings)),
    consoleRoute("GET", "/savings")((_, caller, _) => handleSavings(caller)),
    consoleRoute("POST", "/apps/:appId/_wake")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = true)(handleWake(_, caller))),
    consoleRoute("POST", "/apps/:appId/_reap")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = true)(handleReap(_, caller))),
    consoleRoute("POST", "/apps/:appId/_reset")((ctx, caller, _) => withAppRights(caller, ctx.named("appId"), write = true)(handleReset(_, caller))),
    consoleRoute("GET", "/clever/apps")((_, caller, _) => handleCleverApps(caller)),
    consoleRoute("PUT", "/settings", wantsBody = true)((_, caller, body) => withSuperAdmin(caller)(handleSettings(body, caller)))
  )

  override def frontendExtensions(): Seq[AdminExtensionFrontendExtension] =
    Seq(AdminExtensionFrontendExtension(path = s"$assetsPath/extension.js"))

  override def assets(): Seq[AdminExtensionAssetRoute] = Seq(
    AdminExtensionAssetRoute(s"$assetsPath/icon.svg", (_, _) => Results.Ok(iconCode).as("image/svg+xml").vfuture),
    AdminExtensionAssetRoute(s"$assetsPath/extension.js", (_, _) => Results.Ok(extensionJs).as("application/javascript").vfuture)
  )

  override def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = Seq.empty

  private lazy val extensionJs: String =
    s"""(function() {
       |  const extensionId = "${id.value}";
       |  Otoroshi.registerExtension(extensionId, false, (ctx) => {
       |
       |    const dependencies = ctx.dependencies;
       |    const React = dependencies.react;
       |    const Component = React.Component;
       |    const Table = dependencies.Components.Inputs.Table;
       |    const Form = dependencies.Components.Inputs.Form;
       |    const SelectInput = dependencies.Components.Inputs.SelectInput;
       |    const TextInput = dependencies.Components.Inputs.TextInput;
       |    const BASE = "$boPath";
       |
       |    $pageCode
       |
       |    const feature = {
       |      title: 'Clever Cloud Reaper',
       |      description: 'Put the Clever Cloud apps without traffic to sleep, wake them up on demand',
       |      absoluteImg: '$assetsPath/icon.svg',
       |      link: '/extensions/cloud-apim/clevercloud-reaper',
       |      display: () => true,
       |      icon: () => 'fa-moon',
       |    };
       |
       |    return {
       |      id: extensionId,
       |      categories: [{
       |        title: 'Clever Cloud',
       |        description: 'Clever Cloud integrations',
       |        features: [feature],
       |      }],
       |      features: [feature],
       |      searchItems: [{
       |        action: () => { window.location.href = '/bo/dashboard/extensions/cloud-apim/clevercloud-reaper'; },
       |        env: React.createElement('span', { className: 'fas fa-moon' }, null),
       |        label: 'Clever Cloud Reaper',
       |        value: 'clevercloudreaper',
       |      }],
       |      // the most specific first: the router takes the first that matches
       |      routes: [
       |        {
       |          path: '/extensions/cloud-apim/clevercloud-reaper/edit/:routeId',
       |          component: (props) => React.createElement(CleverCloudReaperRoutePage, props, null),
       |        },
       |        {
       |          path: '/extensions/cloud-apim/clevercloud-reaper',
       |          component: (props) => React.createElement(CleverCloudReaperRoutesPage, props, null),
       |        },
       |      ],
       |    };
       |  });
       |})();
       |""".stripMargin

  // helpers

  private def readBody(body: Body): Future[JsValue] = body match {
    case None         => Json.obj().vfuture
    case Some(source) => source.runFold(ByteString.empty)(_ ++ _).map(bs => Try(Json.parse(bs.utf8String)).getOrElse(Json.obj()))
  }

  private def badRequest(message: String): Future[Result] = Results.BadRequest(Json.obj("error" -> message)).vfuture
  private def notFound(message: String): Future[Result]   = Results.NotFound(Json.obj("error" -> message)).vfuture
  private def forbidden: Future[Result]                    = Results.Forbidden(Json.obj("error" -> "you are not allowed to do that")).vfuture

  private def withSuperAdmin(caller: Caller)(f: => Future[Result]): Future[Result] = if (caller.superAdmin) f else forbidden

  // the routes an app is managed through
  private def routesOf(appId: String, managed: Map[String, ManagedApp]): Seq[NgRoute] = {
    // the ones of the last run of the job: this node may not have the latest routes yet
    val known = memory.state(appId).map(_.routes).getOrElse(Seq.empty).flatMap(id => env.proxyState.rawRoute(id))
    managed.get(appId).map(_.routes.map(_._1)).getOrElse(Seq.empty) ++ known.filter(route => engine.allowed(route, appId))
  }

  // an app is shared by its routes: acting on it takes rights on one of them at least
  private def withAppRights(caller: Caller, appId: Option[String], write: Boolean)(f: String => Future[Result]): Future[Result] =
    appId match {
      case None                          => badRequest("no app id")
      case Some(id) if caller.superAdmin => f(id)
      case Some(id)                      =>
        val allowed = routesOf(id, engine.managedApps()).exists(route => if (write) caller.canWrite(route) else caller.canRead(route))
        if (allowed) f(id) else forbidden
    }

  /** The apps with a route the caller can read. */
  private def readableStates(caller: Caller): Seq[AppState] =
    if (caller.superAdmin) memory.allStates()
    else {
      val managed = engine.managedApps()
      memory.allStates().filter(state => routesOf(state.appId, managed).exists(caller.canRead))
    }

  private def stateJson(appId: String): JsValue = {
    val state = memory.state(appId)
    state.map(_.json.asObject).getOrElse(Json.obj("app_id" -> appId)) ++ Json.obj(
      "last_access" -> memory.lastAccess(appId),
      "reap_at"     -> state.filter(_.status == ReaperStatus.Up).map { s =>
        ReaperRules.lastActivity(s, memory.lastAccess(s.appId)) + s.gracePeriod
      }
    )
  }

  // handlers

  private def handleAccessPush(body: Body): Future[Result] =
    readBody(body).flatMap { json =>
      val accesses = json.asOpt[Map[String, Long]].getOrElse(Map.empty)
      store.recordAccess(accesses).map { merged =>
        memory.mergeAccess(merged)
        Results.Ok(Json.obj("done" -> true))
      }
    }

  private def handleApps(caller: Caller): Future[Result] =
    Results.Ok(JsArray(readableStates(caller).sortBy(_.appId).map(s => stateJson(s.appId)))).vfuture

  private def handleApp(id: String): Future[Result] =
    memory.state(id) match {
      case None    => notFound(s"the app $id is not managed by the reaper")
      case Some(_) => Results.Ok(stateJson(id)).vfuture
    }

  private def handleHistory(id: String, req: RequestHeader): Future[Result] = {
    val page     = req.getQueryString("page").flatMap(_.toIntOption).filter(_ > 0).getOrElse(1)
    val pageSize = req.getQueryString("page_size").flatMap(_.toIntOption).filter(_ > 0).map(Math.min(_, 500)).getOrElse(20)
    store.history(id, (page - 1) * pageSize, pageSize).map(items => Results.Ok(JsArray(items.map(_.json))))
  }

  private def handleAppSavings(id: String): Future[Result] = Results.Ok(savings.appReport(id)).vfuture

  // the savings of the install for the super admins, the ones of the apps they can read for the others
  private def handleSavings(caller: Caller): Future[Result] =
    if (caller.superAdmin) savings.globalReport().map(json => Results.Ok(json))
    else Results.Ok(savings.reportOf(readableStates(caller).map(_.appId).toSet)).vfuture

  private def auditAction(caller: Caller, action: String, what: String, state: AppState, more: JsObject = Json.obj()): Unit =
    caller.audit(
      s"${action}_CLEVERCLOUD_REAPER_APP",
      s"User asked the reaper to $what the Clever Cloud app ${state.name.getOrElse(state.appId)}",
      Json.obj("app_id" -> state.appId, "app_name" -> state.name, "owner_id" -> state.ownerId, "routes" -> state.routes) ++ more
    )

  private def handleWake(id: String, caller: Caller): Future[Result] =
    if (isWorker) badRequest("wake ups are handled by the leaders")
    else {
      // nothing is done for an app that is up, or already on its way
      val sleeping = memory.status(id).exists(s => s == ReaperStatus.Down || s == ReaperStatus.WaitingForShutdown)
      val source   = caller.request.getQueryString("source").filter(_ == trafficSource).getOrElse("manual")
      engine.wake(id).map {
        case None    => Results.NotFound(Json.obj("error" -> s"the app $id is not managed by the reaper"))
        case Some(s) =>
          if (sleeping) auditAction(caller, "WAKE", "wake up", s, Json.obj("source" -> source))
          Results.Ok(stateJson(s.appId))
      }
    }

  private def handleReap(id: String, caller: Caller): Future[Result] =
    if (isWorker) badRequest("only the leaders can do that")
    else
      engine.reap(id, caller.name).map {
        case Left(err) => Results.Conflict(Json.obj("error" -> err))
        case Right(s)  =>
          auditAction(caller, "REAP", "put to sleep", s)
          Results.Ok(stateJson(s.appId))
      }

  private def handleReset(id: String, caller: Caller): Future[Result] =
    if (isWorker) badRequest("only the leaders can do that")
    else
      engine.reset(id, caller.name).map {
        case Left(err) => Results.Conflict(Json.obj("error" -> err))
        case Right(s)  =>
          auditAction(caller, "RESET", "reset", s)
          Results.Ok(stateJson(s.appId))
      }

  private def handleOverview(caller: Caller): Future[Result] = {
    val states   = readableStates(caller)
    val overview = Json.obj(
      "token_configured" -> api.configured,
      "dry_run"          -> conf.dryRun,
      "settings"         -> Json.obj("kill_switch" -> memory.settings.killSwitch),
      "cluster_mode"     -> env.clusterConfig.mode.name,
      "timezone"         -> conf.timezone.getId,
      "interval"         -> conf.interval.toMillis,
      "fast_interval"    -> conf.fastInterval.toMillis,
      "last_tick"        -> Json.obj("at" -> engine.lastTickJson.select("at").asOpt[Long]),
      "super_admin"      -> caller.superAdmin,
      "apps"             -> states.size,
      "by_status"        -> JsObject(ReaperStatus.values.toSeq.map(s => s.toString -> JsNumber(states.count(_.status == s))))
    )
    // how the install is set up, and who changed it
    val details  =
      if (!caller.superAdmin) Json.obj()
      else Json.obj("api_url" -> conf.apiUrl, "settings" -> memory.settings.json, "last_tick" -> engine.lastTickJson)
    Results.Ok(overview ++ details).vfuture
  }

  /** One route with what the reaper knows of it, and the other routes that manage the same app. */
  private def handleRoute(routeId: Option[String], caller: Caller): Future[Result] =
    routeId.flatMap(id => env.proxyState.rawRoute(id)) match {
      case None                                => notFound(s"route ${routeId.getOrElse("")} not found")
      case Some(route) if !caller.canRead(route) => forbidden
      case Some(route)                         =>
        val row      = routeRow(route) - "search"
        val appId    = row.select("reaper").select("app_id").asOpt[String]
        val siblings = appId.toSeq.flatMap { id =>
          engine.managedApps().get(id).toSeq.flatMap(_.routes.map(_._1)).filter(r => r.id != route.id && caller.canRead(r)).distinctBy(_.id)
        }
        Results.Ok(row ++ Json.obj("siblings" -> siblings.map(r => Json.obj("id" -> r.id, "name" -> r.name)))).vfuture
    }

  /**
   * The Clever Cloud app a route leads to, from the hosts of its targets and the domains of the apps
   * the token can see. The apps are listed again when the cached list has no match: the app may be new.
   */
  private def handleDetect(routeId: Option[String], caller: Caller): Future[Result] =
    routeId.flatMap(id => env.proxyState.rawRoute(id)) match {
      case None                                 => notFound(s"route ${routeId.getOrElse("")} not found")
      case Some(route) if !caller.canRead(route) => forbidden
      case Some(route)                          =>
        val hosts = route.backend.targets.map(t => CleverAppIds.host(t.hostname)).distinct
        // only the apps the tenant of the route can manage
        def candidatesIn(apps: Seq[CleverApp]): Seq[AppDetection] =
          CleverAppIds.candidates(route, apps).filter(c => conf.scopes.allows(route.location, c.appId, c.ownerId.orElse(engine.ownerOf(c.appId))))
        def found(candidates: Seq[AppDetection]): Result =
          Results.Ok(candidates.head.json.asObject ++ Json.obj("candidates" -> JsArray(candidates.map(_.json))))
        def none: Result                                 =
          Results.NotFound(
            Json.obj(
              "error" -> s"no Clever Cloud app visible with the api token has the domain of a target of this route (${hosts.mkString(", ")}): choose the app in the list",
              "hosts" -> hosts
            )
          )
        if (!api.configured) {
          // the default domain needs no api call
          val candidates = candidatesIn(Seq.empty)
          (if (candidates.isEmpty) none else found(candidates)).vfuture
        } else
          cleverApps().flatMap {
            case Right(apps) if candidatesIn(apps).nonEmpty => found(candidatesIn(apps)).vfuture
            case _                                          =>
              cleverApps(force = true).map {
                case Left(err)  =>
                  val candidates = candidatesIn(Seq.empty)
                  if (candidates.nonEmpty) found(candidates) else Results.BadGateway(Json.obj("error" -> s"could not list the Clever Cloud apps: $err"))
                case Right(apps) =>
                  val candidates = candidatesIn(apps)
                  if (candidates.isEmpty) none else found(candidates)
              }
          }
    }

  /**
   * The routes of this node, from memory, with what the reaper knows of them, the way the otoroshi
   * tables ask for them:
   *  - `filter.<column>=<text>`: the column contains the text, case insensitive, for any column of a row;
   *  - `sort=<column>&desc=true|false`;
   *  - `page` (from 1) and `page_size`, or `all=true` for every matching route at once.
   * `search`, `reaper` (all, enabled, disabled) and `status` filter as well.
   */
  private def handleRoutes(caller: Caller): Future[Result] = {
    val req      = caller.request
    val search   = req.getQueryString("search").map(_.trim.toLowerCase).filter(_.nonEmpty)
    val reaper   = req.getQueryString("reaper").map(_.trim.toLowerCase).getOrElse("all")
    val status   = req.getQueryString("status").flatMap(ReaperStatus.parse)
    val filters  = req.queryString.toSeq.collect {
      case (key, values) if key.startsWith("filter.") && values.exists(_.trim.nonEmpty) =>
        (key.stripPrefix("filter."), values.head.trim.toLowerCase)
    }
    val sort     = req.getQueryString("sort").map(_.trim).filter(_.nonEmpty).getOrElse("name")
    val desc     = req.getQueryString("desc").contains("true")
    val page     = req.getQueryString("page").flatMap(_.toIntOption).filter(_ > 0).getOrElse(1)
    val pageSize = req.getQueryString("page_size").flatMap(_.toIntOption).filter(_ > 0).map(Math.min(_, 500)).getOrElse(15)
    // refreshed in the background: the vhosts make the guesses better, the list does not wait for them
    if (api.configured && System.currentTimeMillis() - cleverAppsCache.get()._1 > 60000L) cleverApps()
    def text(row: JsObject, column: String): String = row.select(column).asOpt[JsValue] match {
      case Some(JsString(v))  => v.toLowerCase
      case Some(JsNumber(v))  => v.toString
      case Some(JsBoolean(v)) => v.toString
      case _                  => ""
    }
    val filtered = env.proxyState
      .allRawRoutes()
      .filter(caller.canRead)
      .map(routeRow)
      .filter { row =>
        val enabled = row.select("reaper").select("enabled").asOpt[Boolean].getOrElse(false)
        reaper match {
          case "enabled"  => enabled
          case "disabled" => !enabled
          case _          => true
        }
      }
      .filter(row => status.forall(s => row.select("state").select("status").asOpt[ReaperStatus].contains(s)))
      .filter(row => search.forall(s => row.select("search").asOpt[String].exists(_.contains(s))))
      .filter(row => filters.forall { case (column, value) => text(row, column).contains(value) })
    val sorted   = {
      val numeric = filtered.forall(row => row.select(sort).asOpt[JsValue].forall(_.isInstanceOf[JsNumber]))
      val asc     =
        if (numeric) filtered.sortBy(row => row.select(sort).asOpt[Long].getOrElse(0L))
        else filtered.sortBy(row => text(row, sort))
      if (desc) asc.reverse else asc
    }
    val total    = sorted.size
    val all      = req.getQueryString("all").contains("true")
    val items    = (if (all) sorted else sorted.slice((page - 1) * pageSize, page * pageSize)).map(_ - "search")
    val pages    = if (all) 1 else Math.max(1, Math.ceil(total.toDouble / pageSize).toInt)
    Results
      .Ok(Json.obj("total" -> total, "page" -> page, "page_size" -> pageSize, "pages" -> pages, "items" -> JsArray(items)))
      .withHeaders("X-Count" -> total.toString)
      .vfuture
  }

  private val statusLabels: Map[ReaperStatus, String] = Map(
    ReaperStatus.Up                 -> "Up",
    ReaperStatus.Down               -> "Asleep",
    ReaperStatus.WaitingForUp       -> "Waking up",
    ReaperStatus.WaitingForShutdown -> "Going to sleep",
    ReaperStatus.WaitingForInit     -> "Initializing",
    ReaperStatus.Error              -> "Error"
  )

  private def routeRow(route: NgRoute): JsObject = {
    val instance = route.plugins.slots.find(_.plugin == pluginId)
    val config   = instance.flatMap(i => CleverCloudReaperConfig.format.reads(i.config.raw).asOpt)
    val appId    = config.flatMap(_.appId).orElse(detectApp(route).filter(id => engine.allowed(route, id)))
    // nothing is said of an app the tenant of the route is not given
    val allowed  = appId.exists(id => engine.allowed(route, id))
    val managed  = appId.filter(_ => allowed)
    val detected = config.flatMap(_.appId).isEmpty && appId.isDefined
    val enabled  = instance.exists(_.enabled)
    val domains  = route.frontend.domains.map(_.raw)
    val targets  = route.backend.targets.map(t => s"${if (t.tls) "https" else "http"}://${t.hostname}:${t.port}")
    val state    = managed.flatMap(memory.state)
    val access   = managed.flatMap(memory.lastAccess)
    def first(values: Seq[String]): String =
      values.headOption.map(_ + (if (values.size > 1) s" +${values.size - 1}" else "")).getOrElse("")
    Json.obj(
      "id"             -> route.id,
      "name"           -> route.name,
      "enabled"        -> route.enabled,
      "domains"        -> domains,
      "targets"        -> targets,
      "reaper"         -> Json.obj(
        "installed" -> instance.isDefined,
        "enabled"   -> enabled,
        "config"    -> config.map(_.json).getOrElse(JsNull).asValue,
        "app_id"    -> appId,
        "detected"  -> detected,
        "allowed"   -> (appId.isEmpty || allowed)
      ),
      "state"          -> managed.map(stateJson).getOrElse(JsNull).asValue,
      // what the columns of the otoroshi table show, filter and sort on
      "frontend"       -> first(domains),
      "backend"        -> first(targets.map(_.replaceFirst("^https?://", ""))),
      "app"            -> appId.map(id => state.flatMap(_.name).getOrElse(id)).getOrElse("").asInstanceOf[String],
      "reaper_status"  -> (if (enabled) "enabled" else "disabled"),
      "status_label"   -> (if (!enabled) ""
                           else if (appId.isDefined && !allowed) "Not allowed"
                           else state.map(s => statusLabels(s.status)).getOrElse("Pending")),
      "last_access_at" -> (if (enabled) access.getOrElse(0L) else 0L),
      "reap_at"        -> (if (!enabled) 0L
                           else state.filter(_.status == ReaperStatus.Up).map(s => ReaperRules.lastActivity(s, access) + s.gracePeriod).getOrElse(0L)),
      "saved"          -> (if (!enabled || !savings.enabled) BigDecimal(0) else managed.map(id => savings.appTotal(id)).getOrElse(BigDecimal(0))),
      "search"         -> (Seq(route.name, route.id) ++ domains ++ targets ++ appId.toSeq ++ state.flatMap(_.name).toSeq)
        .mkString(" ")
        .toLowerCase
    )
  }

  /**
   * Changes a route the way the admin api does: with its validators, its audit event and its alert. The
   * route is read again from the datastore, the in memory one has its vault secrets resolved.
   */
  private def updateRoute(routeId: Option[String], caller: Caller)(
      f: NgRoute => Future[Either[String, NgRoute]]
  ): Future[Either[Result, NgRoute]] =
    routeId match {
      case None     => Left(Results.BadRequest(Json.obj("error" -> "no route id"))).vfuture
      case Some(id) =>
        env.datastores.routeDataStore.findById(id).flatMap {
          case None                                   => Left(Results.NotFound(Json.obj("error" -> s"route $id not found"))).vfuture
          case Some(route) if !caller.canWrite(route) =>
            Left(Results.Forbidden(Json.obj("error" -> "you are not allowed to change this route"))).vfuture
          case Some(route)                            =>
            f(route).flatMap {
              case Left(err)      => Left(Results.BadRequest(Json.obj("error" -> err))).vfuture
              case Right(changed) =>
                val updated = changed.copy(metadata = changed.metadata + ("updated_at" -> DateTime.now().toString))
                caller.refusal(updated) match {
                  case Some(err) => Left(Results.BadRequest(Json.obj("error" -> err))).vfuture
                  case None      =>
                    env.datastores.routeDataStore.set(updated).map {
                      case false => Left(Results.InternalServerError(Json.obj("error" -> "route not stored ...")))
                      case true  =>
                        caller.audit("UPDATE_ROUTE", "User updated a route", updated.json, Some("RouteUpdatedAlert"))
                        Right(updated)
                    }
                }
            }
        }
    }

  /** The route, if its tenant can manage the app it is set on. */
  private def ifAllowed(route: NgRoute, config: CleverCloudReaperConfig)(updated: => NgRoute): Future[Either[String, NgRoute]] =
    CleverAppIds.resolve(route, config) match {
      case None        => Right(updated).vfuture
      case Some(appId) =>
        engine.checkAllowed(route, appId).map {
          case true  => Right(updated)
          case false =>
            Left(s"the tenant of this route is not given the clever cloud app $appId: a super admin can add it to the 'tenants' setting of the extension")
        }
    }

  private def withPlugin(route: NgRoute, enabled: Boolean, config: CleverCloudReaperConfig): NgRoute = {
    val raw = config.json.asObject
    if (route.plugins.slots.exists(_.plugin == pluginId)) {
      route.copy(plugins = route.plugins.copy(slots = route.plugins.slots.map { slot =>
        if (slot.plugin == pluginId) slot.copy(enabled = enabled, config = NgPluginInstanceConfig(raw)) else slot
      }))
    } else {
      // last: access validators run in order, the authentication plugins come first
      route.copy(plugins = route.plugins.add(NgPluginInstance(plugin = pluginId, enabled = enabled, config = NgPluginInstanceConfig(raw))))
    }
  }

  private def currentConfig(route: NgRoute): CleverCloudReaperConfig =
    route.plugins.slots
      .find(_.plugin == pluginId)
      .flatMap(i => CleverCloudReaperConfig.format.reads(i.config.raw).asOpt)
      .getOrElse(CleverCloudReaperConfig.default)

  private def mergeConfig(current: CleverCloudReaperConfig, patch: JsValue): CleverCloudReaperConfig =
    patch match {
      case obj: JsObject if obj.value.nonEmpty =>
        CleverCloudReaperConfig.format.reads(current.json.asObject ++ obj).getOrElse(current)
      case _                                   => current
    }

  private def handleEnable(routeId: Option[String], body: Body, caller: Caller): Future[Result] =
    readBody(body).flatMap { patch =>
      updateRoute(routeId, caller) { route =>
        val config  = mergeConfig(currentConfig(route), patch)
        val withApp = if (config.appId.isDefined) config else config.copy(appId = detectApp(route))
        if (withApp.appId.isEmpty) Left("the clever cloud app behind this route could not be guessed, please choose one").vfuture
        else ifAllowed(route, withApp)(withPlugin(route, enabled = true, withApp))
      }.flatMap {
        case Left(result) => result.vfuture
        case Right(route) => engine.routeEnabled(route.id).map(_ => Results.Ok(routeRow(route) - "search"))
      }
    }

  private def handleDisable(routeId: Option[String], caller: Caller): Future[Result] =
    updateRoute(routeId, caller) { route =>
      if (!route.plugins.slots.exists(_.plugin == pluginId)) Left("the reaper is not installed on this route").vfuture
      else Right(withPlugin(route, enabled = false, currentConfig(route))).vfuture
    }.flatMap {
      case Left(result) => result.vfuture
      case Right(route) =>
        CleverAppIds.resolve(route, currentConfig(route)).filter(appId => engine.allowed(route, appId)) match {
          // the app is started if no other route keeps it under the reaper, nothing would wake it up otherwise
          case Some(appId) if !isWorker =>
            engine.release(appId, s"the reaper was disabled on route '${route.name}' by ${caller.name}", ignoring = Some(route.id)).map {
              case Left(err) => Results.Ok(routeRow(route) - "search" ++ Json.obj("warning" -> s"could not start the app: $err"))
              case Right(_)  => Results.Ok(routeRow(route) - "search")
            }
          case _                        => Results.Ok(routeRow(route) - "search").vfuture
        }
    }

  private def handleConfig(routeId: Option[String], body: Body, caller: Caller): Future[Result] =
    readBody(body).flatMap { patch =>
      updateRoute(routeId, caller) { route =>
        route.plugins.slots.find(_.plugin == pluginId) match {
          case None       => Left("the reaper is not installed on this route").vfuture
          case Some(slot) =>
            val config = mergeConfig(currentConfig(route), patch)
            ifAllowed(route, config)(withPlugin(route, enabled = slot.enabled, config))
        }
      }.map {
        case Left(result) => result
        case Right(route) => Results.Ok(routeRow(route) - "search")
      }
    }

  /**
   * The apps a caller chooses from: all of them for the super admins. The others get the ones written in
   * the scopes of the routes they can change, and the ones these routes already lead to.
   */
  private def choosableApps(caller: Caller, apps: Seq[CleverApp]): Seq[CleverApp] =
    if (caller.superAdmin) apps
    else {
      val routes    = env.proxyState.allRawRoutes().filter(caller.canWrite)
      val locations = routes.map(_.location).distinct
      val byHost    = CleverAppIds.byHost(apps)
      val leadsTo   = routes
        .flatMap(route => (currentConfig(route).appId.toSeq ++ CleverAppIds.lookup(route, byHost)).map(_ -> route.location))
        .groupMap(_._1)(_._2)
      apps.filter { app =>
        locations.exists(l => conf.scopes.grants(l, app.id, Some(app.ownerId))) ||
        leadsTo.getOrElse(app.id, Seq.empty).exists(l => conf.scopes.allows(l, app.id, Some(app.ownerId)))
      }
    }

  private def handleCleverApps(caller: Caller): Future[Result] =
    if (!api.configured) Results.Ok(Json.arr()).vfuture
    else
      cleverApps(force = caller.request.getQueryString("force").contains("true")).map {
        case Left(err)  => Results.BadGateway(Json.obj("error" -> err.toString))
        case Right(all) =>
          Results.Ok(JsArray(choosableApps(caller, all).map { app =>
            app.json.asObject ++ Json.obj("label" -> s"${app.name} (${app.ownerName.getOrElse(app.ownerId)}) - ${app.id}")
          }))
      }

  private def handleSettings(body: Body, caller: Caller): Future[Result] =
    readBody(body).flatMap { json =>
      val settings = memory.settings.copy(
        killSwitch = json.select("kill_switch").asOpt[Boolean].getOrElse(memory.settings.killSwitch),
        updatedAt = Some(System.currentTimeMillis()),
        updatedBy = Some(caller.name)
      )
      store.saveSettings(settings).map { _ =>
        memory.settings = settings
        logger.info(s"clevercloud reaper kill switch ${if (settings.killSwitch) "on" else "off"} by ${caller.name}")
        caller.audit(
          "UPDATE_CLEVERCLOUD_REAPER_SETTINGS",
          s"User turned the kill switch of the Clever Cloud reaper ${if (settings.killSwitch) "on" else "off"}",
          settings.json,
          Some("CleverCloudReaperSettingsUpdatedAlert")
        )
        Results.Ok(settings.json)
      }
    }
}
