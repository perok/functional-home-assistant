package fh.view.runtime

import api.homeassistant.{HomeAssistantApi, ServiceTarget}
import scala.util.chaining.*
import cats.data.{EitherT, NonEmptyList, OptionT}
import cats.effect.{IO, Resource}
import cats.effect.kernel.Ref
import cats.effect.std.{Mutex, Supervisor}
import cats.syntax.all.*
import fh.view.telemetry.{Diagnostics, Logging, Meters}
import fh.view.build.{
  AddonBootstrap,
  DashboardBuild,
  DumpRefresh,
  LibPackage,
  Minifier,
  Site,
  SystemPkl
}
import fh.view.FHError
import fh.view.auth.{AuthGate, Requirement}
import fh.view.history.{ChartRenderer, History, SeriesSource}
import fh.view.fetch.{
  FetchIdentity,
  FetchKey,
  FetchRequest,
  FetchResolver,
  FetchSnapshot,
  Staged
}
import fh.view.model.{
  Access,
  Theme,
  Ready,
  CallDecl,
  CallField,
  CallId,
  ChromeColors,
  Dashboard,
  NodeId,
  Permission,
  SignalId,
  SlotRead,
  SlotValue,
  Step,
  Value,
  ValueType
}
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.{Decoder, Json, JsonObject}
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.headers.{
  `Cache-Control`,
  `Content-Type`,
  `If-None-Match`,
  ETag
}
import org.typelevel.ci.CIString
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.Tracer

import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.duration.*

/** HTTP surface for the dashboards. Nothing is pushed: a state change is logged
  * once, in the store, each dashboard's step rings the sessions it may owe
  * ([[dashboardSteps]]), and each connection pulls what it is owed ([[pull]]),
  * rendered against its own holds and selections (ADR 0012). Going to another
  * dashboard swaps the session the page's stream serves ([[swap]]), or is a
  * page load of `/d/:slug` where it cannot (ADR 0002).
  */
class Server(
    // Writing is all the server does to HA directly; it reads through the
    // store.
    actions: ServiceCalls,
    stateStore: StateStore,
    site: Server.LiveSite,
    sessions: Sessions,
    gate: AuthGate,
    supervisor: Supervisor[IO],
    assets: AssetCache = AssetCache.empty,
    // The heartbeat beats only while this is true, so the disconnect banner
    // also shows an upstream freeze, not only a browser-side drop.
    healthy: Signal[IO, Boolean] = Signal.constant(true),
    systemPkl: SystemPkl = SystemPkl.empty,
    dumpRefresh: Option[IO[DumpRefresh.Result]] = None,
    windows: Server.SessionWindows = Server.SessionWindows.default,
    tracer: Tracer[IO] = Tracer.noop,
    loggerFactory: LoggerFactory[IO] = Logging.console,
    meters: Meters = Meters.noop,
    fetches: Option[FetchResolver] = None,
    minifier: Minifier = Minifier.none
) {

  private val logger = loggerFactory.getLoggerFromClass(classOf[Server])

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    // Resolved per request: the entrypoint can rename or drop the default.
    case req @ GET -> Root =>
      gate.handleRequirement(
        req,
        Requirement.FromDashboard(None),
        AuthGate.orLogIn(req)
      )(
        site.defaultSlug.flatMap(pageResponse(_, req))
      )
    case req @ GET -> Root / "d" / slug =>
      gate.handleRequirement(
        req,
        Requirement.FromDashboard(Some(slug)),
        AuthGate.orLogIn(req)
      )(
        pageResponse(slug, req)
      )

    // Ungated, like everything the shell needs: it paints before anyone can
    // be logged in.
    case GET -> Root / "assets" / name =>
      assets.serve(name)

    case GET -> Root / "manifest.webmanifest" =>
      chromeColors.flatMap(PwaAssets.manifest)
    case GET -> Root / "sw.js" =>
      PwaAssets.serve("sw.js")
    case GET -> Root / "icon-192.png" =>
      PwaAssets.serve("icon-192.png")
    case GET -> Root / "icon-512.png" =>
      PwaAssets.serve("icon-512.png")

    // Only content-hashed names the manifest lists, so no path sanitising is
    // needed and `immutable` is safe.
    case req @ GET -> Root / "web" / file if FrontendAssets.serves(file) =>
      StaticFile
        .fromResource(s"/web/$file", Some(req))
        .map(
          _.putHeaders(
            Header.Raw(
              CIString("Cache-Control"),
              "public, max-age=31536000, immutable"
            )
          )
        )
        .getOrElseF(NotFound())

    // `/system/pkl/*` serves pkl-lsp, the editor and `fh` on a laptop; the
    // server's own eval resolves offline from the seeded cache. UNGATED — a
    // known hole (issue #166): it is not confirmed pkl-lsp can send a header.

    // Before `:name`, which would match it as `name = "packages"`.
    case GET -> Root / "system" / "pkl" / "packages" =>
      answerErrors(
        systemPkl.packagesIndex.flatMap(json =>
          Ok(json).map(
            _.putHeaders(`Content-Type`(MediaType.application.json))
          )
        )
      )

    // The machine-agnostic scaffold `fh init` writes verbatim (ADR 0010);
    // `.fh/machine.json` is per machine and not served. Before `:name`.
    case GET -> Root / "system" / "pkl" / "base.pkl" =>
      Ok(AddonBootstrap.BaseManifest)
        .map(_.putHeaders(`Content-Type`(MediaType.text.plain)))
    case GET -> Root / "system" / "pkl" / "PklProject" =>
      Ok(AddonBootstrap.ConsumerManifest)
        .map(_.putHeaders(`Content-Type`(MediaType.text.plain)))
    case GET -> Root / "system" / "pkl" / "gitignore" =>
      Ok(AddonBootstrap.GitignoreTemplate)
        .map(_.putHeaders(`Content-Type`(MediaType.text.plain)))

    case req @ GET -> Root / "system" / "pkl" / name =>
      answerErrors(
        systemPkl.module(name).flatMap(systemPklResponse(_, req))
      )

    // pkl's remote-package protocol, so a laptop resolves the instance's own
    // sha256-pinned packages with one `http.rewrites` line (ADR 0010). No cache
    // headers: a proxy-cached zip turns a dev image's changed lib bytes under
    // an unchanged version into a stale-checksum failure.
    case GET -> Root / "system" / "pkl" / "packages" / file =>
      answerErrors(systemPkl.packageArtifact(file).flatMap { bytes =>
        val mediaType =
          if (file.endsWith(".zip")) MediaType.application.zip
          else MediaType.application.json
        Ok(bytes).map(_.putHeaders(`Content-Type`(mediaType)))
      })

    case req @ GET -> Root / "edit" / "node" / slug / id / "debug" =>
      gate.handleRequirement(req, Requirement.Admin)(nodeDebug(slug, id))

    // The body is the wire JSON the Pkl layer emits (ADR 0010, persona 4).
    case req @ POST -> Root / "system" / "push" / slug =>
      gate.handleRequirement(req, Requirement.Admin)(pushResponse(slug, req))

    case req @ GET -> Root / "system" / "diagnostics" =>
      gate.handleRequirement(req, Requirement.Admin)(
        Diagnostics.report().flatMap(Ok(_))
      )

    // Separate from the report: a thread dump pauses every thread.
    case req @ GET -> Root / "system" / "diagnostics" / "threads" =>
      gate.handleRequirement(req, Requirement.Admin)(
        Diagnostics.threadDump.flatMap(plainText)
      )

    case req @ GET -> Root / "system" / "diagnostics" / "fibers" =>
      gate.handleRequirement(req, Requirement.Admin)(
        Diagnostics.fiberDump.flatMap(plainText)
      )

    case req @ POST -> Root / "system" / "dump" / "refresh" =>
      gate.handleRequirement(req, Requirement.Admin)(dumpRefresh match {
        case None         => NotFound()
        case Some(action) =>
          action.flatMap(result => Ok(Server.dumpRefreshJson(result)))
      })

    // The unknown-slug 404 is decided inside the stream ([[sseStream]]). The
    // session `conn` names decides the dashboard: a stream that swapped sessions retries
    // at the URL it was opened with.
    case req @ GET -> Root / "sse" / "dashboard" / path / "patch" =>
      slugOf(req, path).flatMap(slug =>
        gate.handleStream(
          req,
          Some(slug),
          (status, message) =>
            refusedStream(req)(AuthGate.saySo(status, message))
        )(sseStream(slug, req, _))
      )

    case req @ GET -> Root / "sse" / "dashboard" / slug / "recover" =>
      gate.handleStream(req, Some(slug))(recoverStream(slug, _))

    // `domain` is the service's, not always the target's
    // (`homeassistant.toggle` on a `light`). `kind` is `entity`, `area` or
    // `floor`; HA expands the last two (issue #389).
    case req @ POST -> Root / "sse" / "call" / slug / id =>
      req.bodyText.compile.string.flatMap(body =>
        Server.callBody(body) match {
          case Right(b)  => tapCall(req, slug, CallId.parse(id), b)
          case Left(why) => actionRefused(req, why)
        }
      )

    // The query string is the page's, which Back or Forward just moved. The
    // dashboard is the session's; the form naming one is what pages rendered
    // before it was dropped still post.
    case req @ POST -> Root / "sse" / "navigate" => navigate(req)
    case req @ POST -> Root / "sse" / "history"  =>
      withSession(req)((session, renderer) =>
        fromHistory(
          session,
          renderer,
          Server.varChoicesOf(req),
          Server.backOf(req)
        )
      )

    case req @ POST -> Root / "sse" / "history" / path =>
      withSession(req, Some(path))((session, renderer) =>
        fromHistory(
          session,
          renderer,
          Server.varChoicesOf(req),
          Server.backOf(req)
        )
      )
  }

  /** Refused unless this dashboard declares the call and the pressed node
    * places it; then the server runs its own evaluation of it now, the posted
    * values being the one client input (ADR 0023). A missing or failed
    * dashboard permits nothing.
    */
  private def tapCall(
      req: Request[IO],
      slug: String,
      id: CallId,
      body: Server.CallBody
  ): IO[Response[IO]] =
    gate.handleRequirement(req, Requirement.FromDashboard(Some(slug)))(
      (site.permissionFor(Some(slug)), gate.of(req)).flatMapN {
        (permission, user) =>
          permission.callOf(user, id) match
            case None =>
              actionRefused(req, s"no tap on this dashboard makes the call $id")
            case Some(call: Ready.ServiceCall) =>
              (for
                posted <- EitherT.fromEither[IO](
                  Server.postedValues(call.decl, body.posted)
                )
                p <- EitherT(pressed(req, slug, id, call, posted))
                _ <- EitherT.fromEither[IO](
                  Server.seenRefusal(p.seen, body.seen).toLeft(())
                )
              yield p).foldF(actionRefused(req, _), send(req, _))
            case Some(Ready.SetVarCall(d)) => choose(req, slug, id, d, body)
      }
    )

  /** This viewer's choice of a node variable, declared at the nearest node
    * above the pressed one that declares it (issue #209). A refusal clears the
    * pending ask the press wrote (ADR 0025).
    */
  private def choose(
      req: Request[IO],
      slug: String,
      id: CallId,
      d: CallDecl.SetVar,
      body: Server.CallBody
  ): IO[Response[IO]] =
    (for
      (renderer, node) <- EitherT(pressAt(req, slug))
        .leftMap(_ -> Option.empty[String])
      key <- EitherT.fromOption[IO](
        renderer.vars.keyAt(node, d.variable),
        s"no node at or above $node declares the variable '${d.variable}'" ->
          Option.empty[String]
      )
      pending = Option(key.pendingSignal)
      _ <- EitherT(placedAt(slug, renderer, node, id)((_, _, _) => Right(())))
        .leftMap(_ -> pending)
      conn <- EitherT.fromOption[IO](body.conn, "missing conn" -> pending)
    yield (renderer, key, conn)).foldF(
      (why, pending) => actionRefused(req, why, pending),
      (renderer, key, conn) =>
        inSession(
          slug,
          IO.pure(renderer),
          conn,
          actionRefused(
            req,
            Server.NotConnectedMessage,
            Some(key.pendingSignal)
          ),
          actionRefused(req, _, Some(key.pendingSignal)),
          actionRefused(req, _, Some(key.pendingSignal))
        )((session, renderer) => setVar(session, renderer, key, d.value))
    )

  private def pressed(
      req: Request[IO],
      slug: String,
      id: CallId,
      call: Ready.ServiceCall,
      posted: Map[String, Any]
  ): IO[Either[String, Renderer.Pressed]] =
    EitherT(pressAt(req, slug)).flatMapF { (renderer, node) =>
      placedAt(slug, renderer, node, id)((c, placed, at) =>
        renderer.press(call, placed.seen, c, at, posted)
      )
    }.value

  /** The pressed node, the client's claim, and the dashboard's renderer. */
  private def pressAt(
      req: Request[IO],
      slug: String
  ): IO[Either[String, (Renderer, NodeId)]] =
    req.uri.query.params.get(Server.NodeParam).map(NodeId.derived) match
      case None       => IO.pure(Left("the press names no node"))
      case Some(node) =>
        rendererFor(slug).flatMap {
          case None =>
            IO.raiseError(FHError.unavailable(s"dashboard '$slug' is not live"))
          case Some(renderer) => IO.pure(Right(renderer -> node))
        }

  /** `f` over the call `id` as `node` places it now: a set member is its
    * current clause, so a page drawn from another one is refused here when that
    * clause's call differs, and by `seen` when both declare the same call.
    */
  private def placedAt[A](
      slug: String,
      renderer: Renderer,
      node: NodeId,
      id: CallId
  )(
      f: (Ready.Component, Ready.Placed, Shared) => Either[String, A]
  ): IO[Either[String, A]] =
    snapshotOf(slug, renderer)
      .flatMap(decided(renderer, _) { at =>
        renderer
          .componentAt(node, at)
          .flatMap(c => c.calls.values.find(_.id == id).map(c -> _))
          .toRight(s"the node $node does not place the call $id")
          .flatMap((c, placed) => f(c, placed, at))
      })
      .map(_._1)

  private def send(req: Request[IO], p: Renderer.Pressed): IO[Response[IO]] =
    p.service.split('/') match {
      case Array(domain, service) =>
        ServiceTarget.of(p.target, p.exclude) match {
          case Some(target) =>
            callService(
              domain,
              service,
              target,
              Json.fromFields(p.data.toList.map((k, v) => k -> Server.json(v))),
              req
            )
          // Nothing to act on is already the state asked for.
          case None => NoContent()
        }
      case _ =>
        actionRefused(req, s"the service '${p.service}' is not domain/service")
    }

  /** What `renderer` reads now: the snapshot its slug's step published last
    * ([[stepFor]]), never a newer store state, so a session's numbers only move
    * on. Before that step has published one (a start, a swap) it waits for it;
    * a renderer swapped out first reads the store's newest, as its step's first
    * would have been, which the swap repaints anyway.
    */
  private def snapshot(live: Server.LiveSlug, renderer: Renderer): IO[Shared] =
    live.published.get.flatMap {
      case Some(at) if renderer.owns(at) => IO.pure(at)
      case _                             =>
        IO.race(
          live.published.discrete
            .collectFirst { case Some(at) if renderer.owns(at) => at }
            .compile
            .lastOrError,
          live.renderer.discrete
            .find(!_.rendererOf.exists(_ eq renderer))
            .compile
            .drain
        ).flatMap {
          case Left(at) => IO.pure(at)
          case Right(_) => stateStore.current.map(renderer.shared)
        }
    }

  private def snapshotOf(slug: String, renderer: Renderer): IO[Shared] =
    liveFor(slug).flatMap {
      case Some(live) => snapshot(live, renderer)
      case None       => stateStore.current.map(renderer.shared)
    }

  /** `snap` with what `walk` reaches decided: its result, and the version the
    * rest of the send reads, which raises on a fetch-reading decision the walk
    * did not reach.
    */
  private def decided[A](renderer: Renderer, snap: Shared)(
      walk: Shared => A
  ): IO[(A, Shared)] = decidedAt(renderer, snap)(walk)

  /** [[decided]] for one session's step: what reads a variable is `viewer`'s.
    */
  private def decidedFor[A](
      renderer: Renderer,
      snap: Shared,
      viewer: Viewer
  )(walk: Shared => A): IO[(A, Shared)] =
    decidedAt(renderer, snap.viewing(viewer))(walk)

  private def decidedAt[A](renderer: Renderer, snap: Shared)(
      walk: Shared => A
  ): IO[(A, Shared)] =
    renderer.decide(decisionAnswers) { run =>
      val at = snap.asking(run)
      walk(at) -> at
    }

  // A decision reads no viewer's variable (refused at build). The step gets
  // what a page asked first, so the next reads it from the snapshot.
  private def decisionAnswers(reads: Set[SlotRead]): IO[FetchSnapshot] =
    answer(reads.toList, Map.empty).flatTap(got =>
      servedRenderers.flatMap { rs =>
        val deciding =
          reads.filter(r => rs.exists((_, _, d) => d.decidesBy(r.key)))
        hold(deciding, got)(stateStore.asked)
      }
    )

  // Asks again once they are held, as a rule a cache hit: a bucket that rolled
  // while the answer was on its way had its tick then, and an answer held with
  // no tick to come is never replaced, since nobody asks for what is held.
  private def hold(reads: Set[SlotRead], got: FetchSnapshot)(
      put: Map[FetchRequest, HeldAnswer] => IO[Unit]
  ): IO[Unit] =
    put(Server.heldAnswers(reads, got)) *>
      IO.whenA(reads.nonEmpty)(answer(reads.toList, Map.empty).void)

  private def servedRenderers: IO[List[(String, Server.LiveSlug, Renderer)]] =
    site.live
      .flatMap(
        _.toList.traverse((slug, live) =>
          live.renderer.get.map(_.rendererOf.map((slug, live, _)))
        )
      )
      .map(_.flatten)

  /** `keys` are about to move: each some decision reads is answered first, so
    * the step has the value with the change, but only while an open page shows
    * a reader of it. The answer of one nobody shows is dropped (ADR 0031).
    */
  private def rolled(keys: List[FetchKey]): IO[Unit] =
    servedRenderers.flatMap { served =>
      val (deciding, plain) =
        keys.partition(k => served.exists((_, _, r) => r.decidesBy(k)))
      def shown(k: FetchKey): IO[Boolean] =
        served.existsM((slug, live, r) =>
          if (!r.decidesBy(k)) IO.pure(false)
          else
            snapshot(live, r).flatMap(at =>
              sessions
                .forSlug(slug)
                .flatMap(
                  _.existsM(
                    _.state.map(r.showsReader(SourceKey.Fetch(k), _, at))
                  )
                )
            )
        )
      IO.whenA(plain.nonEmpty)(stateStore.rolled(plain, Map.empty)) *>
        IO.whenA(deciding.nonEmpty)(
          deciding
            .filterA(shown)
            .flatMap { wanted =>
              val reads = wanted.collect { case FetchKey.Closed(q) =>
                SlotRead(q, Step.Json)
              }
              answer(reads, Map.empty)
                .flatMap(hold(reads.toSet, _)(stateStore.rolled(deciding, _)))
            }
            // Dropped, whoever shows one asks again.
            .handleErrorWith(e =>
              logger.error(e)("a rolled fetch could not be refreshed") *>
                stateStore.rolled(deciding, Map.empty)
            )
        )
    }

  /** Handled here rather than by [[FHError.handle]], so a test driving the
    * routes without it sees the same response.
    */
  private def answerErrors(io: IO[Response[IO]]): IO[Response[IO]] =
    io.handleErrorWith {
      case e: FHError => FHError.logged(e)
      case err        => InternalServerError(err.getMessage)
    }

  // Declared: as octet-stream a browser downloads the dump instead of showing
  // it.
  private def plainText(body: String): IO[Response[IO]] =
    Ok(body).map(_.withContentType(`Content-Type`(MediaType.text.plain)))

  private def rendererFor(slug: String): IO[Option[Renderer]] =
    liveFor(slug).flatMap(
      _.traverse(_.renderer.get).map(_.flatMap(_.rendererOf))
    )

  /** Test seam: a slug's renderer, cache and doorbell. */
  private[runtime] def liveSlug(slug: String): IO[Server.LiveSlug] =
    liveFor(slug).map(_.getOrElse(sys.error(s"no live slug '$slug'")))

  /** Test seam: reap every connection, so a smoke test reaches a real reconnect
    * without waiting out [[Server.LingerWindow]]. Answers how many.
    */
  private[runtime] def forgetSessions: IO[Int] =
    sessions.all.flatMap { live =>
      live.toList
        .traverse { case (conn, session) =>
          session.tenure.set(Tenure.Reaped) *>
            sessions.deregisterIf(conn, session)
        }
        .as(live.size)
    }

  private def liveFor(slug: String): IO[Option[Server.LiveSlug]] =
    site.liveFor(slug)

  /** One dashboard's step over the store's frames ([[Renderer.step]]): it owns
    * the dashboard's decisions, publishes each frame's snapshot, and rings the
    * doorbell when the frame changed a key this dashboard reads. It decides
    * nothing for a session: each reads the snapshot's log itself, at its own
    * pull ([[Patches.resume]], ADR 0012).
    */
  private def stepFor(
      slug: String,
      live: Server.LiveSlug
  ): Stream[IO, Nothing] =
    live.renderer.discrete
      .switchMap {
        case Server.RendererState.Failed(_) =>
          Stream.eval(stateStore.unwatch(slug)).drain
        case Server.RendererState.Ready(renderer) =>
          // Watched before the frames are subscribed, so a frame this step sees
          // is one the store logged for these reads.
          // Marked after the swap: a page the old renderer painted carries an
          // older number, and one this renderer painted first only repaints.
          Stream.eval(
            stateStore
              .changed(List(SourceKey.Dashboard(slug)))
              .flatMap(m => live.marked.set(Some(renderer.generation -> m))) *>
              stateStore
                .watch(slug, renderer.watched)
                .flatMap(owed => IO.whenA(owed)(live.doorbell.update(_ + 1)))
          ) >>
            // Restarts per renderer: a `Shared` is one renderer's decisions.
            // Published before the ring, so a pull it wakes reads it.
            stateStore.frames
              .evalMapAccumulate(Option.empty[Shared]) {
                case (None, seed) =>
                  IO(renderer.shared(seed.state)).flatMap(first =>
                    live.published.set(Some(first)).as(Some(first) -> false)
                  )
                case (Some(prev), frame) =>
                  IO(renderer.step(prev, frame)).flatMap(stepped =>
                    live.published
                      .set(Some(stepped.next))
                      .as(Some(stepped.next) -> stepped.read)
                  )
              }
              .evalMap((_, read) => IO.whenA(read)(live.doorbell.update(_ + 1)))
      }
      .drain
      .onFinalize(stateStore.unwatch(slug))

  /** The one place a dashboard's step starts or stops: one per registered slug,
    * reconciled against the live registry.
    */
  def dashboardSteps: Stream[IO, Nothing] =
    Stream
      .eval(Ref[IO].of(Map.empty[String, IO[Unit]]))
      .flatMap { active =>
        site.changes.evalMap { registered =>
          active.get.flatMap { current =>
            val toAdd =
              registered.toList.filterNot { case (slug, _) =>
                current.contains(slug)
              }
            val toCancel = current.keySet -- registered.keySet
            for {
              added <- toAdd.traverse { case (slug, live) =>
                supervisor
                  .supervise(stepFor(slug, live).compile.drain)
                  .map(slug -> _.cancel)
              }
              _ <- toCancel.toList.traverse_(current.getOrElse(_, IO.unit))
              _ <- active.set((current ++ added) -- toCancel)
            } yield ()
          }
        }
      }
      .drain

  /** Test seam: await a session before moving an entity. */
  private[runtime] def connectedSessions: Stream[IO, Int] = sessions.liveStreams

  /** Install a pre-evaluated dashboard live (ADR 0010, persona 4). An existing
    * slug's ref is reused, so open connections repaint as on reload. Writes no
    * file: a restart returns to the on-disk dashboards.
    *
    * A pushed slug is never reclaimed while the process lives — nothing can
    * tell when a developer is done with one — and each costs a renderer and a
    * step per frame (TODO2.md).
    */
  def push(validated: Dashboard.Validated): IO[Unit] =
    site.installPushed(
      validated.dashboard.slug,
      Server.RendererState.Ready(Renderer(validated))
    )

  /** The dashboard of the session the stream's `conn` names, else the one in
    * its URL.
    */
  /** The stream's dashboard: its session's, else the one at the page's path (a
    * session this process forgot, on a page that navigated), else its URL's.
    */
  private def slugOf(req: Request[IO], path: String): IO[String] =
    Server
      .connOf(req)
      .flatTraverse(sessions.get)
      .flatMap {
        case Some(session) => IO.pure(session.slug)
        case None          =>
          Server
            .signalsOf(req)
            .flatMap(_.get[String](Server.PathSignal).toOption)
            .flatTraverse(slugAt)
            .map(_.getOrElse(path))
      }

  /** The dashboard a page path names: `d/<slug>`, or `` for the default. */
  private def slugAt(path: String): IO[Option[String]] =
    if (path.isEmpty) site.defaultSlug.map(Some(_))
    else
      IO.pure(
        Option(path.stripPrefix("d/"))
          .filter(s => path.startsWith("d/") && s.nonEmpty && !s.contains('/'))
      )

  /** A navigate intent's POST, `{conn, path, query, back}`: NoContent once its
    * stream carries the target, which the stream then paints; anything else
    * tells the page to load the target instead.
    */
  private def navigate(req: Request[IO]): IO[Response[IO]] =
    req.bodyText.compile.string.flatMap { body =>
      val c = io.circe.parser.parse(body).toOption.map(_.hcursor)
      def field[A: io.circe.Decoder](k: String) =
        c.flatMap(_.get[A](k).toOption)
      (field[String](Server.ConnSignal.toString), field[String]("path")) match
        case (Some(conn), Some(path)) =>
          slugAt(path).flatMap {
            case None       => Conflict()
            case Some(slug) =>
              swap(
                conn,
                Navigation(
                  slug,
                  path,
                  field[String]("query").getOrElse(""),
                  push = !field[Boolean]("back").getOrElse(false)
                )
              ).flatMap(_.fold(Conflict())(_ => NoContent()))
          }
        case _ => Conflict()
    }

  /** Drop a session a later document in the same tab superseded, unless a
    * stream still holds it. Deregistered by reference, so a `conn` a later
    * document reuses is never unrouted.
    */
  private def retire(conn: String): IO[Unit] =
    sessions.get(conn).flatMap {
      case None    => IO.unit
      case Some(s) =>
        s.supersede.flatMap(IO.whenA(_)(sessions.deregisterIf(conn, s)))
    }

  /** The page's stream: [[opening]], then what the session it carries pulls off
    * the doorbell ([[pull]]), reload repaints, HA health and a keepalive
    * comment. All but health and the comment are session steps, delivered
    * through one [[Outlet]] in the order they ran: frames returned to separate
    * branches of a merge reach the client in whichever order the merge takes
    * them. What is the session's is read from the [[PageStream]], so [[swap]]
    * can hand the stream to another session.
    */
  private def sseStream(
      slug: String,
      req: Request[IO],
      allowed: Stream[IO, Boolean]
  ): IO[Response[IO]] =
    for {
      // `None`: a bookmarked SSE URL; every document names its own.
      named = Server.connOf(req)
      conn <- named.fold(IO.randomUUID.map(_.toString))(IO.pure)
      // A reload mints a fresh `conn`, so without this the replaced session
      // lingers a whole window, its values kept in every decision cache.
      _ <- Server.prevConnOf(req).filterNot(_ == conn).traverse_(retire)
      adopted <- adoptOrMint(slug, conn)
      (session, epoch) = adopted
      liveOpt <- liveFor(slug)
      rendererOpt <- liveOpt
        .traverse(_.renderer.get)
        .map(_.flatMap(_.rendererOf))
      _ <- Server
        .cursorAnomaly(req)
        .traverse_(w => logger.warn(w))
      outlet <- Outlet.create
      // The body is pulled after this `for` returns (#75).
      parentSpan <- tracer.currentSpanContext
      // The 404 is decided on this stream's own lookup: a second, route-side
      // read could disagree (slug removed in between) and answer a 200 empty
      // SSE. Nothing is registered yet — that is bracketed to `stream`.
      resp <- liveOpt match
        case None    => NotFound().map(refusedStream(req))
        case Some(l) =>
          (
            SignallingRef[IO].of(
              Server.Serving(conn, session, epoch, l, allowed)
            ),
            Mutex[IO]
          ).mapN(PageStream(req, outlet, _, _)).flatMap { pageStream =>
            val opened = (Stream.exec(
              session.attach(outlet) *> tracer.childOrContinue(parentSpan)(
                tracer
                  .span("dashboard.stream.open", Attribute("fh.slug", slug))
                  .use(span =>
                    session
                      .run(opening(slug, l, session, req, rendererOpt))
                      .flatMap(opened => span.addAttributes(opened.attributes))
                  )
              )
            ) ++
              outlet.frames
                .concurrently(
                  pageStream.serving.discrete.switchMap(c =>
                    Server.paced(c.live.doorbell.discrete.changes, windows.gap)(
                      pull(c.live, c.session),
                      outlet.drained
                    )
                  )
                )
                .merge(
                  pageStream.serving.discrete
                    .switchMap(c => haDownOf(c.session))
                )
                .merge(keepAliveComments))
              // Reaped under it (a shutdown, a test's reap): the tenure ends
              // the stream as well, whichever is seen first.
              .handleErrorWith(e =>
                if (Session.isEnded(e)) Stream.empty
                else Stream.raiseError[IO](e)
              )

            // Bracketed to the stream, not done in the handler: a handler that
            // registers and never reaches a body (it raised, or ember dropped
            // the response) would leak the session into the registry.
            //
            // Release hands what the stream carries at its end to the linger
            // ([[Session.release]]), and only while this stream still owns it:
            // a displaced stream releases after its successor took over.
            //
            // Under the swap lock: read mid-swap, `serving` still named the
            // session left, and the one swapped to stayed held with no stream.
            val stream = Stream.bracket(
              sessions.register(conn, session) *> sessions
                .bindStream(conn, pageStream)
            )(_ =>
              pageStream.swapping.lock.surround(pageStream.serving.get.flatMap {
                c =>
                  sessions.unbindStream(c.conn, pageStream) *>
                    c.session.detach(outlet) *>
                    c.session
                      .release(c.epoch)
                      .flatMap(
                        _.traverse_(
                          reapAfter(c.conn, c.session, _, windows.linger)
                        )
                      )
              })
              // Only when this stream minted it; a document already knows its own.
            ) >> (Stream.emits(
              Option
                .when(named.isEmpty)(connPatch(conn))
                .toList
            ) ++ opened)

            Ok(
              Server
                .untilRevoked(
                  pageStream.serving.discrete
                    .switchMap(c => c.allowed.merge(ruleMoved(c.live)))
                )(stream)
                // A second stream for one session displaces the first: two
                // sharing one position would each skip what the other was sent.
                // Asked of the session served NOW: a swap retires the one it
                // leaves after it is no longer served.
                //
                // OUTSIDE `untilRevoked`: fs2 interruption is scoped, so
                // interrupting a branch of that merge ends the branch without
                // the merge completing (the revocation branch is
                // `Stream.never`), and the body never ends.
                .interruptWhen(
                  pageStream.serving.discrete.switchMap(c =>
                    c.session.tenure.discrete.evalMap(t =>
                      pageStream.serving.get.map(now =>
                        (now.session eq c.session) && t != Tenure.Held(c.epoch)
                      )
                    )
                  )
                )
            )
          }
    } yield resp

  /** Health, only when it differs from what this session's page was told:
    * health can move between the render and the connect, and the next
    * transition may be hours away.
    */
  private def haDownOf(session: Session): Stream[IO, SseFrame] =
    healthy.discrete.changes.evalMapFilter { h =>
      val down = !h
      session.haDown.modify {
        case Some(`down`) => (Some(down), None)
        case _            =>
          (
            Some(down),
            Some(
              Datastar.patchSignals(
                Map(Server.HaDownSignal -> Json.fromBoolean(down))
              )
            )
          )
      }
    }

  /** [[Server.NavSignal]] for a page painted by `r`. */
  private def navOf(r: Renderer): IO[Json] =
    site
      .navigable(r.reloadHash)
      .map(paths => Json.fromValues(paths.map(Json.fromString)))

  private def connPatch(conn: String): SseFrame =
    Datastar.patchSignals(Map(Server.ConnSignal -> Json.fromString(conn)))

  /** The page stream serving `conn` swaps its session for a new one on
    * `to.slug`, whose opening is sent on that same stream; the session it
    * leaves sends nothing more and is dropped. The new `conn` is sent first, so
    * a retry from here on adopts the new session. `None` when no stream serves
    * `conn`, the dashboard is not served, the page may not open it, or its
    * head's unpatchable part is not the page's: the page loads it instead.
    */
  private[runtime] def swap(
      conn: String,
      to: Navigation
  ): IO[Option[String]] =
    sessions.streamOf(conn).flatMap {
      case None             => IO.none
      case Some(pageStream) =>
        pageStream.swapping.lock.surround(
          // Asked again under the lock: a stream that ended, or swapped away
          // from `conn`, while this waited is not one to swap.
          sessions.streamOf(conn).flatMap {
            case Some(s) if s eq pageStream =>
              (
                pageStream.serving.get.flatMap(_.live.renderer.get),
                liveFor(to.slug),
                gate.streamAccess(pageStream.request, Some(to.slug))
              ).flatMapN {
                case (from, Some(l), Right(allowed)) =>
                  l.renderer.get.flatMap(target =>
                    (from.rendererOf, target.rendererOf) match
                      case (Some(f), Some(t)) if f.reloadHash == t.reloadHash =>
                        swappedTo(pageStream, to, l, allowed, f, t).map(Some(_))
                      case _ => IO.none
                  )
                case _ => IO.none
              }
            case _ => IO.none
          }
        )
    }

  private def swappedTo(
      pageStream: PageStream,
      to: Navigation,
      l: Server.LiveSlug,
      allowed: Stream[IO, Boolean],
      from: Renderer,
      target: Renderer
  ): IO[String] =
    for {
      was <- pageStream.serving.get
      next <- IO.randomUUID.map(_.toString)
      session <- Session.create(to.slug, supervisor, logger)
      _ <- session.adopt
      _ <- sessions.register(next, session)
      // Detached, then a step queued behind it: once that returns, nothing the
      // old session ran before reaches the outlet after the new one's opening.
      _ <- was.session.detach(pageStream.outlet)
      _ <- was.session.update(identity).recover {
        case e if Session.isEnded(e) => ()
      }
      // The head the page has, if it is `from`'s: an edit's repaint still
      // queued behind the detach never reached it.
      painted <- was.session.state.map(_.painter)
      leaving = painted match
        case Painter.By(stamp, _) if stamp.patchHash == from.patchHash =>
          Some(from)
        case _ => None
      _ <- pageStream.outlet.put(
        Vector(connPatch(next), Datastar.script(to.leaveCall))
      )
      _ <- session.attach(pageStream.outlet)
      // Where a page load would open its variables, before the URL's choices.
      snap <- snapshot(l, target)
      _ <- session.update(
        _.copy(initialValues = target.initialValuesFor(snap.states))
      )
      nav <- navOf(target)
      // The page's cursor and choices are the dashboard it leaves, so the
      // request carries only the query it opens at, and the opening repaints.
      _ <- session.run(
        opening(
          to.slug,
          l,
          session,
          to.openingRequest,
          Some(target),
          Some(Navigated(leaving, to, next, nav))
        )
      )
      _ <- pageStream.serving.set(Server.Serving(next, session, 1, l, allowed))
      _ <- sessions.bindStream(next, pageStream) *> sessions.unbindStream(
        was.conn,
        pageStream
      )
      _ <- was.session
        .release(was.epoch)
        .flatMap(_.traverse(was.session.relinquish))
        .flatMap(gone =>
          IO.whenA(gone.contains(true))(
            sessions.deregisterIf(was.conn, was.session)
          )
        )
    } yield next

  /** The error page's stream ([[errorPage]]): renderer transitions as reloads,
    * and nothing else — no session, cursor or holds. The one slug lookup is
    * here for the same reason as in [[sseStream]]. The slug leaving the site
    * reloads too: a boot whose site would not evaluate serves only the
    * placeholder, which the repair removes rather than recovers.
    */
  private def recoverStream(
      slug: String,
      allowed: Stream[IO, Boolean]
  ): IO[Response[IO]] =
    liveFor(slug).flatMap {
      case None       => NotFound()
      case Some(live) =>
        val left = gone(live).as(Server.reloadPatch)
        Ok(
          Server.untilRevoked(allowed)(
            recoverTransitions(live).merge(left).merge(keepAliveComments)
          )
        )
    }

  private def gone(live: Server.LiveSlug): Stream[IO, Unit] =
    site.changes.find(!_.values.exists(_ eq live)).void

  /** False once an open page has to pass the gate again: its dashboard is gone,
    * or admits others than when it opened.
    */
  private def ruleMoved(live: Server.LiveSlug): Stream[IO, Boolean] =
    gone(live)
      .merge(
        live.renderer.discrete
          .map(_.rendererOf.map(_.access))
          .unNone
          .filterWithPrevious(_ != _)
          .drop(1)
          .void
      )
      .as(false)

  /** A page (it names its `conn`) whose stream is refused is told to reload,
    * since the bundle would retry the refusal for days ([[Server.SseRetry]]).
    * The page's own GET meets the same gate and holds no stream when refused,
    * so this cannot loop.
    */
  private def refusedStream(
      req: Request[IO]
  )(refusal: Response[IO]): Response[IO] =
    if (Server.connOf(req).isEmpty) refusal
    else
      Response[IO](Status.Ok).withEntity(
        Stream.emit(Server.reloadPatch).covary[IO]
      )

  /** Reload on every change except an unchanged `Failed`, which the page
    * already shows (a reload would loop). The first element is the connection
    * marker: a comment under `Failed`, or a reload if the fix landed between
    * the page's render and this connect.
    */
  private def recoverTransitions(
      live: Server.LiveSlug
  ): Stream[IO, SseFrame] =
    live.renderer.discrete.zipWithPrevious.map {
      case (None, st) =>
        Some(
          if (st.rendererOf.isDefined) Server.reloadPatch
          else Server.recoverOpenMarker
        )
      case (prev, st) =>
        Option.unless(unchangedFailed(prev, st))(Server.reloadPatch)
    }.unNone

  private def unchangedFailed(
      prev: Option[Server.RendererState],
      current: Server.RendererState
  ): Boolean =
    (prev, current) match
      case (
            Some(Server.RendererState.Failed(m1)),
            Server.RendererState.Failed(m2)
          ) =>
        m1 == m2
      case _ => false

  private val keepAliveComments: Stream[IO, SseFrame] =
    Stream.awakeEvery[IO](Server.KeepAliveInterval).as(Server.keepAliveComment)

  /** What this client is owed for the keys the step's newest snapshot's log
    * names after its position, which then moves to that snapshot: its log is
    * complete up to its own version.
    *
    * Answers the frames it queued: [[Server.paced]] waits after a pull that
    * sent something.
    */
  private[runtime] def pull(
      live: Server.LiveSlug,
      session: Session
  ): IO[List[SseFrame]] =
    session.run { was =>
      live.renderer.get.flatMap(installed =>
        swapAnswer(session, installed, was) match
          case Some(swap) =>
            swap.map(st => Session.Step(st.next, st.frames, st.frames))
          case None => owed(live, session, installed, was)
      )
    }

  /** A session painted under no renderer this one can resume (an unpainted one)
    * repaints.
    */
  private def owed(
      live: Server.LiveSlug,
      session: Session,
      installed: Server.RendererState,
      was: SessionState
  ): IO[Session.Step[List[SseFrame]]] =
    (for
      renderer <- OptionT.fromOption[IO](installed.rendererOf)
      at <- OptionT.liftF(snapshot(live, renderer))
      if at.version > was.position
      s <- OptionT.liftF(checked(renderer, was))
    yield (renderer, s, at))
      .semiflatMap { (renderer, s, at) =>
        s.painter match
          case Painter.By(p, _) if p eq renderer.generation =>
            changed(live, renderer, s, at, s.processed).map {
              case (Nil, next)     => Session.Step(next, Nil, Nil)
              case (patches, next) =>
                // The number rides LAST, which makes it an ack: a client
                // echoing it applied what came before. Through `encode`, so it
                // merges with a trailing signal frame and stays a separate
                // event after an element one.
                val frames = Patches.encode(
                  patches :+ Addressed(Server.cursorPatch(next.sent))
                )
                Session.Step(next, frames, frames)
            }
          case _ =>
            repaint(session, renderer.generation, renderer)(was)
              .map(st => Session.Step(st.next, st.frames, st.frames))
      }
      .getOrElse(Session.Step(was, Nil, Nil))

  /** What `s` is owed for every key the logs name after `from`, its own
    * sources' and the store's with what the step derived, at snapshot `at`; `s`
    * then has processed up to it. `lost`: `from` is where a page that missed a
    * send did reach.
    */
  private def changed(
      live: Server.LiveSlug,
      renderer: Renderer,
      s: SessionState,
      at: Shared,
      from: Reached,
      lost: Boolean = false
  ): IO[(List[Addressed], SessionState)] = {
    val keys = at.log.since(from.store + 1) :::
      at.derived.since(from.store + 1) ::: s.log.since(from.own + 1)
    val viewer = renderer.viewer(s, at)
    val read =
      if (!renderer.reads(keys)) IO.pure(Nil)
      else
        Patches.resume(
          renderer,
          live.cache,
          keys,
          at,
          decisionAnswers,
          answer(_, viewer.env),
          viewer,
          from,
          lost = lost
        )
    read.map { patches =>
      val next = s.decided(viewer)
      patches -> next.copy(
        position = at.version,
        sent = if (patches.isEmpty) s.sent else Reached(at.version, next.own)
      )
    }
  }

  /** Runs [[Opening.of]]. A stale theme or title is patched in front of a
    * resume or a repaint ([[headPatches]]); a navigation, which always repaints
    * (its request has no cursor), carries its head in its landing
    * ([[Patches.landing]]). Either ends with the number of the snapshot it read
    * and the session-wide signals ([[Server.openingSignals]]): a banner frame
    * lost in flight is restated there too.
    */
  private def openingPatches(
      slug: String,
      live: Server.LiveSlug,
      session: Session,
      req: Request[IO],
      navigated: Option[Navigated],
      s: SessionState
  ): IO[Session.Step[Server.Opened]] =
    (
      live.renderer.get,
      healthy.get,
      live.marked.get,
      stateStore.version
    ).flatMapN { (installed, up, marked, head) =>
      val cursor = Server.cursorOf(req)
      val serving = installed.rendererOf.map(_.generation)
      val opening = Opening.of(
        serving = serving,
        cursor = cursor,
        s = s,
        marked = marked.collect { case (r, m) if serving.exists(_ eq r) => m },
        head = head
      )
      def staleHead(renderer: Renderer): List[SseFrame] =
        if (cursor.exists(_.patchHash != renderer.patchHash))
          Server.headPatches(renderer, slug, assets.rewrite)
        else Nil
      def opened(
          renderer: Renderer,
          next: SessionState,
          head: List[SseFrame],
          frames: List[SseFrame]
      ): IO[Session.Step[Unit]] =
        session.haDown
          .set(Some(!up))
          .as(
            Session.Step(
              next,
              head ++ frames ++ (
                // With the variables: a stream that died between a press's
                // patch and its commit left them disagreeing.
                Server.openingSignals(
                  renderer,
                  next.values,
                  next.sent,
                  haDown = !up,
                  Server.backAskOf(req)
                ) :: navigated.toList.map(_.landingSignals(renderer, next))
              ),
              ()
            )
          )
      // A forgotten session's own numbers start above the ones its page holds.
      val base = (s.painter, cursor) match
        case (Painter.Unpainted, Some(c)) => s.copy(own = s.own max c.send.own)
        case _                            => s
      ((installed.rendererOf, opening) match
        case (Some(renderer), Opening.Resume(lost)) =>
          // No log names a forgotten session's choices, and its page's DOM can
          // be ahead of the values it echoes: a press's fill lands, the stream
          // dies before its commit (OracleSuite: Lose, Press, Forget). So every
          // variable is logged, and what each decides is sent again.
          val moved = s.painter match
            case Painter.Unpainted => renderer.vars.defaults.keys.toList
            case _                 => Nil
          for {
            at <- snapshot(live, renderer)
            read <- changed(
              live,
              renderer,
              if (moved.isEmpty) base
              else base.ownEvent(moved.map(SourceKey.Var(_))),
              at,
              lost.getOrElse(base.processed),
              lost.isDefined
            )
            (patches, next) = read
            step <- opened(
              renderer,
              next.copy(
                sent = Reached(at.version, next.own),
                // A forgotten session's page, now this renderer's: what it
                // holds is what the logs name after its echo, whole.
                painter = (s.painter, lost) match
                  case (Painter.Unpainted, Some(e)) =>
                    Painter.By(renderer.generation, e)
                  case _ => next.painter
              ),
              staleHead(renderer),
              patches.map(_.patch.toSse)
            )
          } yield step
        case (Some(renderer), Opening.Repaint(reason)) =>
          for {
            _ <- logger.debug(s"$slug: the opening repaints ($reason)")
            snap <- snapshot(live, renderer)
            viewer = renderer.viewer(base, snap)
            page <- pageAnswers(renderer, snap, viewer)
            (fragments, at) = page
            (head, frames) = navigated.fold(
              staleHead(renderer) -> Patches.repaint(
                renderer,
                at,
                Viewing(fragments)
              )
            ) { n =>
              val h = Server.head(renderer, slug, assets.rewrite, n.leaving)
              (h.sheets.toList ++ h.scripts.toList) -> Patches.landing(
                renderer,
                at,
                Viewing(fragments),
                h.elements + n.landedShell(renderer)
              )
            }
            step <- opened(
              renderer,
              base
                .decided(viewer)
                .painted(renderer.generation, snap.version),
              head,
              frames
            )
          } yield step
        // A failed slug: the error page is a reload away.
        case _ =>
          IO.pure(
            Server.reloaded(
              s,
              installed.rendererOf.fold[AnyRef](installed)(_.generation)
            )
          )
      ).map(
        Server.Opened.of(
          if (installed.rendererOf.isDefined) opening else Opening.Reload
        )
      )
    }

  /** The first step of a stream. A forgotten session's carried variables are
    * adopted first, so it keeps its tabs and its open popup, and a reconnect
    * does not orphan the dialog on screen.
    */
  private def opening(
      slug: String,
      live: Server.LiveSlug,
      session: Session,
      req: Request[IO],
      served: Option[Renderer],
      navigated: Option[Navigated] = None
  )(s: SessionState): IO[Session.Step[Server.Opened]] =
    served
      .fold(IO.pure(s)) { r =>
        checked(r, s).flatMap(adoptCarriedVars(_, r, req)).flatMap { adopted =>
          warnAnomalies(r, r.vars.env(adopted.values)).as(adopted)
        }
      }
      .flatMap(openingPatches(slug, live, session, req, navigated, _))

  /** A step under a renderer other than the one `s`'s page was painted under
    * answers as a swap: a reload when the head's unpatchable part moved
    * ([[Renderer.reloadHash]]: a theme script that ran cannot be undone) or to
    * or from the error page, which has no root; else the repaint. `None` when
    * the page is this renderer's, or not painted yet.
    */
  private def swapAnswer(
      session: Session,
      installed: Server.RendererState,
      s: SessionState
  ): Option[IO[Session.Step[Unit]]] =
    val stamp: AnyRef = installed.rendererOf.fold(installed)(_.generation)
    (s.painter, installed.rendererOf) match
      case (Painter.Unpainted, _)                  => None
      case (Painter.By(p, _), _) if p eq stamp     => None
      case (Painter.Reloading(i), _) if i eq stamp =>
        Some(IO.pure(Session.Step(s, Nil, ())))
      case (Painter.By(p, _), Some(r)) if p.reloadHash == r.reloadHash =>
        Some(repaint(session, p, r)(s))
      case _ => Some(IO.pure(Server.reloaded(s, stamp)))

  private def repaint(
      session: Session,
      prev: Renderer.Stamp,
      r: Renderer
  )(was: SessionState): IO[Session.Step[Unit]] = checked(r, was).flatMap { s =>
    // What is chosen NOW, not what this stream connected with: presses since
    // have moved the session's variables.
    snapshotOf(session.slug, r)
      .flatMap { snap =>
        val viewer = r.viewer(s, snap)
        pageAnswers(r, snap, viewer).map { (fragments, shared) =>
          val head =
            if (prev.patchHash != r.patchHash)
              Server.headPatches(r, session.slug, assets.rewrite)
            else Nil
          val painted =
            Patches.repaint(r, shared, Viewing(fragments))
          val next = s
            .decided(viewer)
            .painted(r.generation, snap.version)
          Session.Step(
            next,
            head ++ painted ++
              // A value the edit refused is the declared one again, which the
              // page's committed signal and its URL mirror must follow.
              Option
                .when(s.values != was.values)(
                  Datastar.patchSignals(
                    VarKey.committedSignals(r.vars.committed(s.values))
                  )
                )
                .toList :+
              // The hashes as well: a swap can move them.
              Server.cursorSignals(r, next.sent),
            ()
          )
        }
      }
  }

  /** The page's answers, and the version its render reads. */
  private def pageAnswers(
      renderer: Renderer,
      snap: Shared,
      viewer: Viewer
  ): IO[(FetchSnapshot, Shared)] =
    decidedFor(renderer, snap, viewer)(
      renderer.fetchesForPage(_, viewer.env)
    ).flatMap((reads, shared) => answer(reads, viewer.env).map(_ -> shared))

  /** Set a node variable for this viewer and send what it moves (issue #209,
    * [[commitVars]]).
    *
    * The untrusted value is checked ([[Renderer.refusals]]) before it is kept.
    * `None` drops the choice, so the variable holds what it opened at again.
    * Committed last even when no bytes moved: the commit ends the pending ask
    * (ADR 0025).
    */
  private def setVar(
      session: Session,
      renderer: Renderer,
      key: VarKey,
      chosen: Option[String]
  )(s: SessionState): IO[Session.Step[Unit]] = {
    val proposed = chosen.fold(s.vars - key)(v => s.vars + (key -> v))
    for {
      snap <- snapshotOf(session.slug, renderer)
      viewer = renderer.viewer(s, snap)
      shown <- declarersShown(renderer, snap, viewer, List(key))
      _ <- IO.raiseWhen(
        (renderer.vars.readersOf(key).isEmpty &&
          renderer.vars.picksDecidedBy(key).isEmpty) || !shown(key)
      )(
        FHError.notFound(
          s"no node this viewer is shown reads the variable '${key.name}' declared on '${key.declarer}'"
        )
      )
      _ <- renderer.refusals(s.initialValues ++ proposed) match {
        case Nil     => IO.unit
        case refused =>
          IO.raiseError(FHError.badCondition(refused.mkString("; ")))
      }
      // Not `decided(viewer)`: what the check made is the pull's to log, at
      // a number after the one it reads from.
      step <- commitVars(session, renderer, s, proposed, List(key))
    } yield step
  }

  /** Back or Forward moved the URL to `url`'s variables (`.inHistory()`, ADR
    * 0005): each one in the URL is read again as a page load reads it, a
    * refused value dropped, and whatever moved is re-rendered as a press would.
    * One kept out of the URL is left alone, since its absent parameter would
    * read as its default.
    */
  private def fromHistory(
      session: Session,
      renderer: Renderer,
      url: Map[VarKey, String],
      back: Option[String]
  )(s: SessionState): IO[Session.Step[Unit]] = {
    val inUrl = renderer.vars.inUrl
    val (proposed, refused) = renderer.adopt(
      s.initialValues,
      s.vars.filterNot((k, _) => inUrl(k)),
      url.view.filterKeys(inUrl).toMap
    )
    val before = renderer.vars.committed(s.values)
    val after = renderer.vars.committed(s.initialValues ++ proposed)
    val moved = after.keys.filter(k => before.get(k) != after.get(k)).toList
    for {
      _ <- IO.whenA(refused.nonEmpty)(
        logger.warn(
          s"a history entry carried choices no reader takes, ignored: ${refused.mkString("; ")}"
        )
      )
      step <- commitVars(
        session,
        renderer,
        s,
        proposed,
        moved,
        // Every URL value with the token: the page compares them with the entry.
        back.fold(Map.empty)(b =>
          VarKey.committedSignals(after.view.filterKeys(inUrl).toMap) +
            (Server.BackSignal -> Json.fromString(b))
        )
      )
    } yield step
  }

  /** Which of `keys` this viewer is shown the declarer of, at its values before
    * the write.
    */
  private def declarersShown(
      renderer: Renderer,
      snap: Shared,
      viewer: Viewer,
      keys: List[VarKey]
  ): IO[Set[VarKey]] =
    decidedFor(renderer, snap, viewer) { at =>
      val open = renderer.picks.chosen(at)
      keys.filter(k => renderer.picks.visibleNode(k.declarer, open, at)).toSet
    }.map(_._1)

  /** Keep `proposed`, already checked: `keys` are changes to this session's own
    * sources, logged at the next number and sent as any change is
    * ([[changed]]), with the HA changes already waiting. Unpaced. Committed
    * last even when no bytes moved: the commit ends the pending ask (ADR 0025).
    */
  private def commitVars(
      session: Session,
      renderer: Renderer,
      s: SessionState,
      proposed: Map[VarKey, String],
      keys: List[VarKey],
      answer: Map[SignalId, Json] = Map.empty
  ): IO[Session.Step[Unit]] = {
    val before = renderer.vars.committed(s.values)
    val after = renderer.vars.committed(s.initialValues ++ proposed)
    val moved = keys.filter(k => before.get(k) != after.get(k))
    for {
      live <- liveFor(session.slug).flatMap(
        _.liftTo[IO](Server.notServed(session.slug))
      )
      at <- snapshot(live, renderer)
      chosen = s.copy(vars = proposed)
      read <- changed(
        live,
        renderer,
        // A press of what is already chosen is no change.
        if (moved.isEmpty) chosen
        else chosen.ownEvent(moved.map(SourceKey.Var(_))),
        at,
        s.processed
      )
      (patches, next) = read
    } yield Session.Step(
      next,
      Server.commitFrames(
        patches,
        next.sent,
        after.view.filterKeys(keys.toSet).toMap,
        answer
      ),
      ()
    )
  }

  /** `s` as `renderer` takes it ([[Renderer.recheck]]), where a session's
    * values meet a renderer: a dashboard edit while its stream was down misses
    * [[repaint]], so every such entry checks, and only once per renderer.
    */
  private def checked(
      renderer: Renderer,
      s: SessionState
  ): IO[SessionState] = {
    val (ok, refused) = renderer.recheck(s)
    IO.whenA(refused.nonEmpty)(
      logger.warn(
        s"the dashboard changed under choices it no longer takes, reset: ${refused.mkString("; ")}"
      )
    ).as(ok)
  }

  /** A session this process forgot (a restart, a reap) would start at the
    * declared values and reset every bar on the opening frame. The reconnect
    * still carries what the server last committed, the page's URL and where the
    * page opened each variable a URL mirror compares to, so they are adopted
    * ([[carriedVars]], [[carriedInitials]]), each value under the check every
    * other entry passes: one stale value costs only its own variable. Only into
    * a session that painted nothing: a live session's choices are all of them,
    * since a commit can be lost with the stream it rode, and a choice cleared
    * while down is an absent key the page still carries (OracleSuite: Press,
    * Drop, Back reopened the popup).
    */
  private def adoptCarriedVars(
      s: SessionState,
      renderer: Renderer,
      req: Request[IO]
  ): IO[SessionState] =
    s.painter match
      case Painter.Unpainted =>
        val (opened, early) = renderer.adopt(
          Map.empty,
          Map.empty,
          Server
            .carriedInitials(req, renderer)
            .removedAll(s.initialValues.keys)
        )
        val starts = s.initialValues ++ opened
        val (kept, late) = renderer.adopt(
          starts,
          s.vars,
          Server.carriedVars(req, renderer).removedAll(s.vars.keys)
        )
        val refused = early ++ late
        IO.whenA(refused.nonEmpty)(
          logger.warn(
            s"a reconnect carried choices no reader takes, ignored: ${refused.mkString("; ")}"
          )
        ).as(s.copy(initialValues = starts, vars = kept))
      case _ => IO.pure(s)

  /** With no resolver wired only a render that reads a fetch raises, so a
    * dashboard without charts still works.
    */
  private def answer(
      wanted: List[SlotRead],
      env: VarEnv
  ): IO[FetchSnapshot] =
    (fetches, wanted) match {
      case (Some(resolver), qs) if qs.nonEmpty =>
        FetchSnapshot
          .resolve(
            resolver,
            qs,
            env,
            FetchIdentity.Instance
          )
      // Keep the env: `FetchSnapshot.empty` would resolve declared values.
      case _ => IO.pure(FetchSnapshot.of(Map.empty, env))
    }

  /** Back or Forward under `conn`, as one step of its session; success is
    * NoContent. With no session it is NoContent too: the stream is down, and
    * the session its reconnect makes takes the URL's variables
    * ([[carriedVars]]), so the repaint shows what Back moved to. Refused
    * otherwise (no `conn`, another dashboard's, a page a dashboard edit
    * replaced: [[swapAnswer]]), the page reloads at its URL with a notice (ADR
    * 0024): the browser has already moved the URL, and the session's choices
    * disagree with it, so a popup Back closed would stay open.
    */
  private def withSession(
      req: Request[IO],
      path: Option[String] = None
  )(
      f: (Session, Renderer) => SessionState => IO[Session.Step[Unit]]
  ): IO[Response[IO]] = {
    def lost(slug: String)(why: String) =
      logger.info(s"Back reloaded a page on '$slug': $why") *>
        Ok(
          Json.obj(
            Server.ReloadSignal -> Json.fromString(Server.BackReloadedNotice)
          )
        )
    req.bodyText.compile.string
      .map(io.circe.parser.parse(_).toOption.flatMap(connOf))
      .flatMap {
        case None       => lost(path.getOrElse("a page"))("missing conn")
        case Some(conn) =>
          // The session's dashboard; with none, the one the URL names, else
          // the default, so a stranger is still asked to log in first.
          sessions.get(conn).flatMap {
            case Some(session) =>
              historyIn(req, session.slug, conn, lost(session.slug))(f)
            case None =>
              gate.handleRequirement(req, Requirement.FromDashboard(path))(
                NoContent()
              )
          }
      }
  }

  private def historyIn(
      req: Request[IO],
      slug: String,
      conn: String,
      lost: String => IO[Response[IO]]
  )(
      f: (Session, Renderer) => SessionState => IO[Session.Step[Unit]]
  ): IO[Response[IO]] =
    gate.handleRequirement(req, Requirement.FromDashboard(Some(slug)))(
      inSession(
        slug,
        rendererFor(slug).flatMap(_.liftTo[IO](Server.notServed(slug))),
        conn,
        gone = NoContent(),
        lost,
        lost
      )(f)
    )

  /** `f` as one step of `conn`'s session, once the request is admitted. No
    * session for `conn` is `gone`; one on another slug is `lost`; any other
    * refusal is `refuse`, each with its message.
    */
  private def inSession(
      slug: String,
      served: IO[Renderer],
      conn: String,
      gone: IO[Response[IO]],
      lost: String => IO[Response[IO]],
      refuse: String => IO[Response[IO]]
  )(
      f: (Session, Renderer) => SessionState => IO[Session.Step[Unit]]
  ): IO[Response[IO]] =
    served
      .flatMap { renderer =>
        // Only the stream makes a session: a press carries too little of the
        // page to rebuild one (ADR 0024).
        sessions.get(conn).flatMap {
          case None                                  => gone
          case Some(session) if session.slug != slug =>
            lost(Server.WrongSlugMessage)
          case Some(session) =>
            session
              .run(was =>
                checked(renderer, was).flatMap { s =>
                  // Pressed on the page the old renderer painted, which may
                  // have meant something else by it: repainted, not run.
                  swapAnswer(
                    session,
                    Server.RendererState.Ready(renderer),
                    s
                  ) match
                    case Some(swap) =>
                      swap.map(st => Session.Step(st.next, st.frames, false))
                    case None =>
                      f(session, renderer)(s)
                        .map(st => Session.Step(st.next, st.frames, true))
                }
              )
              .flatMap(ran =>
                if ran then NoContent()
                else refuse(Server.DashboardChangedMessage)
              )
        }
      }
      // A 4xx becomes a refusal; a 5xx is our bug and stays with
      // [[FHError.handle]] rather than showing the user an internal message.
      .recoverWith {
        case e: FHError if e.status < 500 => refuse(e.message)
      }

  private def connOf(body: Json): Option[String] =
    body.hcursor.get[String](Server.ConnSignal).toOption

  /** Adopt `conn`'s session, or mint one under the same id: it painted nothing,
    * so its opening repaints (bytes, never staleness). The reaper may win the
    * race with the adopt for the same reason.
    */
  private def adoptOrMint(slug: String, conn: String): IO[(Session, Int)] =
    sessions
      .get(conn)
      .map(_.filter(_.slug == slug))
      .flatMap(_.flatTraverse(s => s.adopt.map(_.map(s -> _))))
      .flatMap {
        case Some(adopted) => IO.pure(adopted)
        // A session minted by its own stream is Held(1) from birth.
        case None =>
          Session
            .create(slug, supervisor, logger)
            .flatTap(_.adopt)
            .flatTap(reapUnregistered(conn, _))
            .map(_ -> 1)
      }

  /** A stream registers the session it minted only once its body runs. One that
    * never does (the slug is not served, or the response was dropped first)
    * would stay `Held(1)` with nothing to reap it, its owner kept on the
    * supervisor until shutdown.
    */
  private def reapUnregistered(conn: String, session: Session): IO[Unit] =
    supervisor
      .supervise(
        IO.sleep(windows.adoption) *>
          sessions
            .get(conn)
            .flatMap(current =>
              IO.unlessA(current.exists(_ eq session))(
                session.tenure.update {
                  case Tenure.Held(1) => Tenure.Reaped
                  case t              => t
                }
              )
            )
      )
      .void

  /** Drop `conn`'s session after `after`, unless its tenure moved off
    * `expected` — for a document that never opened a stream ([[Tenure.Fresh]])
    * and a stream that ended ([[Tenure.Lingering]]). [[Session.relinquish]] and
    * [[Session.adopt]] decide on one ref, so a reconnect during the sleep makes
    * this fail rather than race.
    */
  private def reapAfter(
      conn: String,
      session: Session,
      expected: Tenure,
      after: FiniteDuration
  ): IO[Unit] =
    supervisor
      .supervise(
        IO.sleep(after) *>
          session
            .relinquish(expected)
            .flatMap(IO.whenA(_)(sessions.deregisterIf(conn, session)))
      )
      .void

  private def warnAnomalies(renderer: Renderer, env: VarEnv): IO[Unit] =
    renderer.picks.selectionAnomalies(env).traverse_(w => logger.warn(w))

  private def callService(
      domain: String,
      service: String,
      target: ServiceTarget,
      serviceData: Json,
      req: Request[IO]
  ): IO[Response[IO]] =
    actions
      .call(req, domain, service, target, serviceData)
      .attempt
      .flatMap {
        case Right(_)  => NoContent()
        case Left(err) =>
          // Not retried: a toggle run twice is back where it started, and a
          // failure here cannot say whether HA ran it.
          actionRefused(req, Option(err.getMessage).getOrElse(err.toString))
      }

  /** Every refused action answers 200 with signals, never 4xx: the pinned
    * bundle drops a non-200 body unread (ADR 0024). The signals set the pressed
    * control's `_<node>__error`, clear the `pending` ask a choice wrote (ADR
    * 0025) and raise `_toast`. The node is the client's claim from the query
    * string; nothing is authorized off it.
    */
  private def actionRefused(
      req: Request[IO],
      message: String,
      pending: Option[String] = None
  ): IO[Response[IO]] =
    Ok(Server.actionSignals(req, message, pending))

  /** The live state of every entity a node binds, for the editor preview's
    * overlay. An unknown node is `[]`.
    */
  private def nodeDebug(slug: String, id: String): IO[Response[IO]] =
    rendererFor(slug).flatMap {
      case None           => NotFound()
      case Some(renderer) => nodeDebugJson(slug, renderer, id)
    }

  private def nodeDebugJson(
      slug: String,
      renderer: Renderer,
      id: String
  ): IO[Response[IO]] =
    snapshotOf(slug, renderer)
      .flatMap(snap =>
        decided(renderer, snap)(
          renderer.entitiesForNode(NodeId.derived(id), _)
        ).map((entities, _) => snap.states -> entities)
      )
      .flatMap { (states, entities) =>
        val arr = Json.arr(entities.map { e =>
          states.get(e) match {
            case Some(st) =>
              Json.obj(
                "entity_id" -> Json.fromString(e),
                "state" -> Json.fromString(st.state),
                "attributes" -> Json.fromFields(st.attributes.toList)
              )
            case None =>
              Json.obj(
                "entity_id" -> Json.fromString(e),
                "state" -> Json.Null,
                "attributes" -> Json.obj()
              )
          }
        }*)
        Ok(arr)
      }

  /** Validated by the same [[DashboardBuild.decode]] as the eval path, and a
    * failure goes back as a 400 — the pushing developer has no server logs. The
    * URL's slug wins over the body's. A pushed site names its own slugs and is
    * all-or-nothing.
    */
  private def pushResponse(slug: String, req: Request[IO]): IO[Response[IO]] =
    answerErrors(
      req.bodyText.compile.string
        .map(io.circe.parser.parse)
        .flatMap {
          case Left(err) =>
            BadRequest(s"push body is not JSON: ${err.getMessage}")
          case Right(json)
              if json.asObject.exists(_.contains(Site.DashboardsKey)) =>
            pushSite(json)
          case Right(json) =>
            (site.defaults.get, site.serving)
              .flatMapN((defaults, serving) =>
                DashboardBuild.decode(
                  json,
                  defaults,
                  slug = Some(slug),
                  minifier = minifier,
                  serving = serving.values
                )
              )
              .flatMap(v => push(v).as(v))
              .flatMap(v =>
                Ok(
                  s"pushed ${v.dashboard.slug} (${v.dashboard.cards.size} cards)"
                )
              )
        }
    )

  private def pushSite(json: Json): IO[Response[IO]] =
    site.serving
      .flatMap(live => Site.decode(json, minifier = minifier, live = live))
      .flatMap { site =>
        site.dashboards.collect { case (slug, Left(err)) =>
          s"'$slug': $err"
        } match {
          case Nil =>
            val ready = site.dashboards.collect { case (slug, Right(v)) =>
              slug -> v
            }
            ready.traverse_ { case (_, v) => push(v) } *>
              this.site.setPreferred(site.default) *>
              this.site.settle(site.defaults, minifier) *>
              Ok(
                s"pushed ${ready.size} dashboard(s): ${site.slugs.mkString(", ")}"
              )
          case errors =>
            BadRequest(
              s"site push rejected (${errors.size} dashboard(s) failed):\n" +
                errors.mkString("\n")
            )
        }
      }

  /** `no-cache` is the load-bearing header: `dump.pkl` changes under a fixed
    * URL, and a stored copy would offer completions for devices that are gone.
    * The ETag serves browser/editor JS; pkl-core 0.32.1 does no conditional
    * requests at all.
    */
  private def systemPklResponse(
      text: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val etag = EntityTag(LibPackage.sha256(text.getBytes(UTF_8)))
    val fresh = req.headers
      .get[`If-None-Match`]
      .exists {
        case `If-None-Match`(None)       => true
        case `If-None-Match`(Some(tags)) =>
          tags.exists(t => t.tag == etag.tag)
      }
    val cacheControl = `Cache-Control`(CacheDirective.`no-cache`())
    if (fresh) NotModified().map(_.putHeaders(ETag(etag), cacheControl))
    else
      Ok(text).map(
        _.withContentType(`Content-Type`(MediaType.text.plain))
          .putHeaders(ETag(etag), cacheControl)
      )
  }

  /** The theme of whatever `/` serves now; `None` falls back to the committed
    * colours ([[PwaAssets.manifest]]).
    */
  private def chromeColors: IO[Option[ChromeColors]] =
    site.defaultSlug
      .flatMap(site.liveFor)
      .flatMap(_.flatTraverse(_.renderer.get.map {
        case Server.RendererState.Ready(r)  => r.chromeColors
        case Server.RendererState.Failed(_) => None
      }))

  private def pageResponse(slug: String, req: Request[IO]): IO[Response[IO]] =
    liveFor(slug).flatMap {
      case None       => notServedPage(slug, req)
      case Some(live) => pageFor(slug, live, req)
    }

  /** Not an empty 404, which Chrome replaces with its own error page. */
  private def notServedPage(
      slug: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val baseHref = Server.ingressPrefixOf(req).fold("/")(p => s"$p/")
    val name = Server.escapeHtml(slug)
    NotFound(
      s"""<!doctype html>
         |<html>
         |<head>
         |  <meta charset="utf-8">
         |  <meta name="viewport" content="width=device-width, initial-scale=1">
         |  <base href="$baseHref">
         |  <title>No dashboard $name</title>
         |</head>
         |<body>
         |  <h1>No dashboard '$name'</h1>
         |  <p><a href="./">Go to the home dashboard</a></p>
         |</body>
         |</html>""".stripMargin
    ).map(_.withContentType(`Content-Type`(MediaType.text.html)))
  }

  private def pageFor(
      slug: String,
      live: Server.LiveSlug,
      req: Request[IO]
  ): IO[Response[IO]] =
    (live.renderer.get, IO.randomUUID.map(_.toString)).flatMapN {
      (state, conn) =>
        state match
          case Server.RendererState.Failed(message) =>
            errorPage(slug, message, req)
          case Server.RendererState.Ready(renderer) =>
            // The renderer's own snapshot: its number is below the marker of
            // any renderer installed after it.
            snapshot(live, renderer).flatMap(pageOn(slug, renderer, conn, req))
    }

  private def pageOn(
      slug: String,
      renderer: Renderer,
      conn: String,
      req: Request[IO]
  )(snap: Shared): IO[Response[IO]] = {
    // Narrowed to declarations: an undeclared URL key would become a
    // signal name in the opening frame. A refused one is dropped, not a
    // 400: a link outlives the layout it was copied from.
    val initialValues = renderer.initialValuesFor(snap.states)
    val (choices, refused) = renderer.adopt(
      initialValues,
      Map.empty,
      Server
        .varChoicesOf(req)
        .view
        .filterKeys(renderer.vars.defaults.contains)
        .toMap
    )
    IO.whenA(refused.nonEmpty)(
      logger.warn(
        s"a link carried choices no reader takes, ignored: ${refused.mkString("; ")}"
      )
    ) *> renderPage(
      slug,
      renderer,
      conn,
      req,
      choices,
      initialValues,
      snap
    )
  }

  /** The dashboard document for a `Ready` slug. The document mints this
    * client's session: it is the first send, and the numbers it was painted at
    * are what its stream resumes from.
    */
  private def renderPage(
      slug: String,
      renderer: Renderer,
      conn: String,
      req: Request[IO],
      choices: Map[VarKey, String],
      initialValues: Map[VarKey, String],
      // What the document is walked at, and its number.
      snap: Shared
  ): IO[Response[IO]] = {
    // The document is the first send, a painting at its own first number.
    val opened = SessionState.initial
      .copy(
        vars = choices,
        initialValues = initialValues,
        checkedBy = Some(renderer.generation)
      )
      .painted(renderer.generation, snap.version)
    val viewer = renderer.viewer(opened, snap)
    val env = viewer.env
    val editMode = req.uri.query.params.get("edit").contains("1")
    for {
      // Read once: the banner rendered and the value recorded as told must
      // agree, or the stream repeats it or skips a real change.
      live <- healthy.get
      navigable <- navOf(renderer)
      // Decided before the head: the walk reaches decisions at once, where a
      // slot's answers it waits for below. The session starts with what they
      // decided; the walk's own are its alone.
      decidedPage <- decidedFor(renderer, snap, viewer)(
        renderer.fetchesForPage(_, env)
      )
      (reads, shared) = decidedPage
      session <- Session
        .create(
          slug,
          supervisor,
          logger,
          opened.decided(viewer)
        )
        .flatTap(_.haDown.set(Some(!live)))
      _ <- sessions.register(conn, session)
      _ <- reapAfter(conn, session, Tenure.Fresh, windows.adoption)
      // Captured now: the walk runs when the body is pulled, after this `for`
      // returns, and would otherwise open its own trace (#75).
      parentSpan <- tracer.currentSpanContext
      _ <- warnAnomalies(renderer, env)
      restore = Server.Restore(
        conn,
        Some(
          Server.Cursor(renderer.reloadHash, renderer.patchHash, opened.sent)
        )
      )
      // Answered while the head goes out, so a cold chart's fetch overlaps
      // the browser fetching stylesheets (architecture §0). A
      // `CompletableFuture`, not a `Deferred`: the waiter is the synchronous
      // walk on a blocking thread. Cancelled with the body, or a walk parked
      // on it never wakes.
      pending = new java.util.concurrent.CompletableFuture[FetchSnapshot]()
      fetch <- answer(reads, env).attempt
        .flatMap { r =>
          IO {
            val _ = r.fold(pending.completeExceptionally, pending.complete)
          }
        }
        .onCancel(IO(pending.cancel(false)).void)
        .start
      // The walk writes straight into the response body, so a render holds
      // one node rather than the page and the head arrives first. This
      // `IO.blocking` is why a suite that fetches documents runs on the real
      // clock: `TestControl` cannot run `readOutputStream`'s two blocking sides.
      body = fs2.io
        .readOutputStream[IO](Server.PageChunkBytes) { os =>
          IO.blocking {
            // Buffered: each small write is a `synchronized` call into
            // `StreamEncoder`, 729 kB of churn per page open
            // (`RenderBench.pageWalkStreamUnbuffered` vs `pageWalkStream`).
            val w = new java.io.BufferedWriter(
              new java.io.OutputStreamWriter(os, UTF_8),
              Server.PageChunkBytes
            )
            var painted = 0
            pageInto(
              Sink.streaming(w),
              slug,
              sink => {
                // Out of the buffer, or the head waits for the answers too.
                if (!pending.isDone) w.flush()
                painted = renderer.renderPageInto(
                  sink,
                  shared,
                  Viewing(Server.awaitAnswers(pending))
                )
              },
              renderer.themeColorTags,
              renderer.bannersTag,
              renderer.stylesheets.map(assets.rewrite),
              renderer.deferredStylesheets.map(assets.rewrite),
              renderer.scripts.map(assets.rewrite),
              renderer.inlineScripts,
              renderer.title,
              Server.ingressPrefixOf(req),
              restore,
              editMode,
              haDown = !live,
              committed = renderer.vars.committed(initialValues ++ choices),
              initialValues = Server.initialSeeds(renderer, initialValues),
              path = Server.pathOf(req),
              navigable = navigable
            )
            // Flush, not close: `readOutputStream` owns the stream.
            w.flush()
            painted.toLong
          }.flatMap { painted =>
            tracer.currentSpanOrNoop.flatMap(
              _.addAttribute(Attribute("fh.nodes", painted))
            ) *> meters.pageNodes.record(painted)
          }.pipe(walk =>
            tracer.childOrContinue(parentSpan)(
              tracer.span("dashboard.page.walk").surround(walk)
            )
          )
        }
        // A throw mid-walk is a bug (the walk is pure over a `Validated`), so
        // it is only logged.
        .onFinalizeCase {
          case Resource.ExitCase.Errored(e) =>
            logger.warn(e)(s"page render for '$slug' failed mid-walk")
          case _ => IO.unit
        }
        .onFinalize(fetch.cancel)
      resp <- Ok(body)
    } yield resp
      .withContentType(`Content-Type`(MediaType.text.html))
      .putHeaders(Server.Unbuffered)
  }

  /** A self-contained page for a slug whose build failed: no theme, session or
    * cursor. It reloads when [[recoverStream]] says the fix landed.
    */
  private def errorPage(
      slug: String,
      message: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val baseHref = Server.ingressPrefixOf(req).fold("/")(p => s"$p/")
    val title = Server.escapeHtml(slug)
    val body =
      s"""<!doctype html>
         |<html>
         |<head>
         |  <meta charset="utf-8">
         |  <meta name="viewport" content="width=device-width, initial-scale=1">
         |  <base href="$baseHref">
         |  <title>Dashboard $title</title>
         |  <script type="module" src="${Server.DatastarScript}"></script>
         |</head>
         |<body data-init="@get('sse/dashboard/$slug/recover', ${Server.SseRetry})">
         |  <div data-signals="{${Server.ReloadSignal}: false}"
         |       data-effect="$$${Server.ReloadSignal} && window.location.reload()">
         |    <h1>Dashboard $title failed to build</h1>
         |    <pre>${Server.escapeHtml(message)}</pre>
         |    <p>Fix the source in the editor — the dashboard reloads automatically.</p>
         |    <p><a href="edit/file/${Site.EntryFile}">Edit ${Site.EntryFile}</a></p>
         |  </div>
         |</body>
         |</html>""".stripMargin
    Ok(body).map(_.withContentType(`Content-Type`(MediaType.text.html)))
  }

  /** The document shell around the body. Every app URL is relative to the
    * emitted `<base href>` (`/`, or the ingress prefix), so fragments arriving
    * later need no per-connection rewriting.
    */
  private def pageInto(
      out: Sink,
      slug: String,
      bodyInto: Sink => Unit,
      themeColorTags: String,
      bannersTag: String,
      stylesheets: List[String],
      deferredStylesheets: List[String],
      scripts: List[String],
      inlineScripts: List[String],
      title: Option[String],
      ingressPrefix: Option[String],
      restore: Server.Restore,
      editMode: Boolean,
      haDown: Boolean,
      // Seeded ahead of the body: a control seeding its own highlight could
      // only name the declared value, and would mirror it into the URL over
      // the viewer's choice until connect.
      committed: Map[VarKey, String],
      // Each initial transform's value, which its URL mirror leaves off.
      initialValues: Map[VarKey, String],
      // The page's path, and those it can navigate to by repaint.
      path: String,
      navigable: Json
  ): Unit = {
    // Inline card and theme scripts are emitted verbatim (authored source, not user
    // input); as classic scripts they run before the deferred modules.
    // `onload=null` first: some browsers fire `onload` again after the swap.
    val links = (
      // `fhHead` adds after the anchor and replaces what is marked.
      List("""  <meta name="fh-sheets">""") ++
        stylesheets.map(href =>
          s"""  <link rel="stylesheet" href="$href" data-fh-head>"""
        ) ++
        deferredStylesheets.map(href =>
          s"""  <link rel="preload" as="style" href="$href" onload="this.onload=null;this.rel='stylesheet'" data-fh-head>
             |  <noscript><link rel="stylesheet" href="$href"></noscript>""".stripMargin
        ) ++
        scripts
          .map(src => s"""  <script type="module" src="$src"></script>""") ++
        inlineScripts.map(js => s"""  <script>$js</script>""")
    ).mkString("\n")
    val baseHref = ingressPrefix.fold("/")(p => s"$p/")
    val pageTitle = Server.titleTag(title, slug)
    val editAssets =
      if (!editMode) ""
      else
        s"""<link rel="stylesheet" href="edit/overlay.css">
           |<script>window.__FH_EDIT__={"slug":"$slug","base":"$baseHref"};</script>
           |<script src="${FrontendAssets.url(
            "overlay"
          )}"></script>""".stripMargin
    // Two banners, separately sourced: HA down is the server's fact
    // (`healthy`, pushed as a signal); the SSE transport down only the client
    // can see, through [[Server.StreamEvent]] (not `datastar-fetch`, which
    // fires for every fetch — see the re-dispatch in `shell.ts`). A dead
    // transport freezes `haDown`, so the HA banner waits on `$_sse == 0`
    // (`theme.pkl`'s `offlineBanners`).
    // 2 = gave up, 1 = trying, 0 = fine.
    val sseState =
      "evt.detail.type === 'retries-failed' ? 2 : " +
        "(evt.detail.type === 'retrying' || evt.detail.type === 'error') ? 1 : 0"
    // 2 latches: any later event classifies as 0, and a `finished` in the same
    // debounce window swallowed the failure before it painted. Only a reload
    // gets out, which is all that reconnects once retries are exhausted.
    val sseLatched = s"$$${Server.SseSignal} >= 2 ? 2 : ($sseState)"
    // Inline, or the banners flash before the deferred module runs; and not
    // in CSS, because `data-show` only clears the inline `display`.
    val hidden = """style="display:none""""
    // Debounced so a visibility refetch or the outgoing page of a reload does
    // not flash "Reconnecting…". The pinned parser wants `__debounce.600ms`;
    // the docs' `.debounce_600ms` silently becomes part of the event name.
    val sseEvent = s"${Server.StreamEvent}__document__debounce.600ms"
    // Back and Forward post the entry's whole query string (ADR 0005): held
    // until the server answers where the browser can, after the URL moved
    // where it cannot. Every popup close is a `history.back()`, so this is
    // also where a popup is closed from. Back to another dashboard's URL
    // navigates there.
    val fromHistory =
      s"""
         |     data-on:popstate__window="${Server.backCall}"
         |     data-on:fh-back__window="${Server.heldBackCall}"""".stripMargin
    val varSeed = committed.toList
      .sortBy(_._1.committedSignal)
      .map { (key, v) =>
        s", ${key.committedSignal}: '${Server.escapeHtml(Server.escapeJsString(v))}', ${key.pendingSignal}: ''"
      }
      .mkString + initialValues.toList
      .sortBy(_._1.initialValueSignal)
      .map { (key, v) =>
        s", ${key.initialValueSignal}: '${Server.escapeHtml(Server.escapeJsString(v))}'"
      }
      .mkString
    val varClear = "\n  " + Server.varShell(committed.keys)
    // `bannersTag` arrives with the theme's class rules applied.
    val connBanner =
      s"""<div data-signals="{${Server.HaDownSignal}: $haDown, ${Server.SseSignal}: 0, ${Server.ToastSignal}: '', ${Server.ReloadSignal}: false, ${Server.BackSignal}: '', ${Server.BackAskSignal}: '', ${Server.ConnSignal}: '${Server
          .escapeJsString(restore.conn)}', ${Server.PathSignal}: '${Server
          .escapeHtml(
            Server.escapeJsString(path)
          )}', ${Server.PathAskSignal}: '', ${Server.NavSignal}: ${Server
          .escapeHtml(
            navigable.noSpaces
          )}$varSeed}"
         |     data-effect="$$${Server.ReloadSignal} && fhReload($$${Server.ReloadSignal})"$fromHistory
         |     data-on-signal-patch-filter="{include:/^${Server.ToastSignal}$$/}"
         |     data-on-signal-patch="$$${Server.ToastSignal} && (fhToast($$${Server.ToastSignal}), $$${Server.ToastSignal} = '')"
         |     data-on:$sseEvent="$$${Server.SseSignal} = $sseLatched">
         |  <div $hidden ${Server.PendingSweep}></div>
         |  <div $hidden data-effect="fhBackAnswered($$${Server.BackSignal})"></div>$varClear
         |$bannersTag
         |</div>""".stripMargin
    val _ = out.append(s"""<!doctype html>
       |<html lang="en">
       |<head>
       |  <meta charset="utf-8">
       |  <meta name="viewport" content="width=device-width, initial-scale=1">
       |  $themeColorTags
       |  <base href="$baseHref">
       |  <link rel="manifest" href="${PwaAssets.manifestUrl}">
       |  <link rel="icon" href="icon-192.png">
       |  $pageTitle
       |  <script>${Server.ShellScript}</script>
       |  <script>${Server.swRegisterCall}</script>
       |$links
       |  <script type="module" src="${Server.DatastarScript}"></script>
       |</head>
       |<body data-init="@get('sse/dashboard/$slug/patch${restore.query}', ${Server.SseRetry})">
       |<script>fhConn('${Server.escapeJsString(restore.conn)}')</script>
       |$connBanner
       |""".stripMargin)
    bodyInto(out)
    val _ = out.append(s"""
       |$editAssets
       |<script>${Server.scrollCall(slug)}</script>
       |</body>
       |</html>
       |""".stripMargin)
  }
}

object Server {

  /** What a page's stream serves now, all of it swapped together: the session,
    * the epoch it holds it at, its dashboard, and the page's access to that
    * dashboard.
    */
  private[runtime] final case class Serving(
      conn: String,
      session: Session,
      epoch: Int,
      live: LiveSlug,
      allowed: Stream[IO, Boolean]
  )

  /** A `Failed` dashboard stays registered and watched, is served as an error
    * page, and recovers on the next good reload.
    */
  private[runtime] enum RendererState:
    case Ready(renderer: Renderer)
    case Failed(message: String)

    def rendererOf: Option[Renderer] = this match
      case Ready(r)  => Some(r)
      case Failed(_) => None

  /** One slug's renderer, its render cache and its doorbell. The doorbell
    * counts rings: a frame changing a key the renderer reads, or a swap. A
    * session wakes on a ring and reads the step's snapshot, so rings landing
    * while it renders collapse into one pull, and a frame the dashboard reads
    * none of, which is most of a house's traffic, wakes nobody.
    */
  private[runtime] case class LiveSlug(
      renderer: SignallingRef[IO, RendererState],
      // The same cache across swaps, emptied by each ([[install]]).
      cache: RenderCache,
      doorbell: SignallingRef[IO, Long],
      // The number the serving renderer's marker was logged at
      // ([[SourceKey.Dashboard]]), beside that renderer: a page echoing an
      // older one was painted by another.
      marked: Ref[IO, Option[(Renderer.Stamp, Long)]],
      // The step's newest snapshot, set before it rings ([[stepFor]]).
      published: SignallingRef[IO, Option[Shared]]
  ) {

    /** Empties the cache after the swap, not before, or a pull that read the
      * old renderer just ahead of the set refills it. One already rendering can
      * still install afterwards; its entry holds its bytes, not the renderer
      * ([[Renderer.generation]]). Then rings, so an idle session steps and
      * meets the swap ([[swapAnswer]]).
      */
    def install(state: RendererState): IO[Unit] =
      renderer.set(state) *> cache.clear *> doorbell.update(_ + 1)
  }

  private[runtime] object LiveSlug {
    def of(state: RendererState): IO[LiveSlug] =
      SignallingRef[IO].of(state).flatMap(create)

    def create(renderer: SignallingRef[IO, RendererState]): IO[LiveSlug] =
      (
        RenderCache.create,
        SignallingRef[IO].of(0L),
        Ref[IO].of(Option.empty[(Renderer.Stamp, Long)]),
        SignallingRef[IO].of(Option.empty[Shared])
      ).mapN(LiveSlug(renderer, _, _, _, _))
  }

  /** Only a `FromSite` slug may be reclaimed by a reload (ADR 0010), and one
    * whose content is unchanged is not re-installed: a write rotates the log
    * and repaints every browser. The content is the model, not the renderer —
    * two evaluations of an unedited file give equal models, different
    * renderers.
    */
  private[runtime] enum Origin {
    case FromSite(content: Either[String, Content])
    case Pushed
  }

  /** What a reload compares: the model AND its resolved theme and rule, since
    * the site's are outside the model and can change on their own.
    */
  private[runtime] case class Content(
      dashboard: Dashboard,
      worn: Theme,
      access: Access
  )
  private[runtime] object Content {
    def of(validated: Dashboard.Validated): Content =
      Content(validated.dashboard, validated.worn, validated.access)
  }

  private[runtime] case class Entry(live: LiveSlug, origin: Origin)

  /** `Rebuilt` logs nothing: the reload's summary line covers it. */
  private[runtime] enum Change {
    case Added(slug: String, error: Option[String])
    case Broke(slug: String, error: String)
    case Recovered(slug: String)
    case Rebuilt(slug: String)
    case Removed(slug: String)

    def describe: (String, Option[String]) = this match {
      case Added(slug, None)      => (slug, Some(s"Dashboard '$slug' added"))
      case Added(slug, Some(err)) =>
        (slug, Some(s"Dashboard '$slug' added, but broken: $err"))
      case Broke(slug, err) =>
        (slug, Some(s"Dashboard '$slug' is now broken: $err"))
      case Recovered(slug) => (slug, Some(s"Dashboard '$slug' recovered"))
      case Rebuilt(slug)   => (slug, None)
      case Removed(slug)   =>
        (slug, Some(s"Dashboard '$slug' removed (no longer in the site)"))
    }
  }

  /** The live counterpart of the entrypoint's `dashboards` map (ADR 0021).
    * [[changes]] starts and stops the dashboard steps, so installing a slug is
    * starting its step. An evaluated site is diffed here ([[applySite]]),
    * against the content kept beside each slug, not by the caller.
    */
  private[runtime] class LiveSite(
      entries: SignallingRef[IO, Map[String, Entry]],
      // May name a slug that no longer exists.
      preferred: Ref[IO, Option[String]],
      // For a dashboard pushed alone; `None` until an entrypoint has
      // evaluated.
      val defaults: Ref[IO, Option[Site.Defaults]],
      // The slug the boot registered its `Failed` state under, so a workspace
      // that never evaluated shows the error at `/`, not a 404.
      fallback: String
  ) {

    def liveFor(slug: String): IO[Option[LiveSlug]] =
      entries.get.map(_.get(slug).map(_.live))

    /** What anyone may do on one dashboard (issue #89). `None` means `/`, so
      * `/` is gated by whatever it serves. Uncached, so a reload's access
      * change applies on the next request.
      */
    def permissionFor(slug: Option[String]): IO[Permission] =
      slug
        .fold(defaultSlug)(IO.pure)
        .flatMap(liveFor)
        .flatMap {
          case None       => IO.pure(Permission.none)
          case Some(live) =>
            live.renderer.get.map {
              case RendererState.Ready(r) =>
                Permission(r.access, r.callOf)
              // Its page carries build diagnostics.
              case RendererState.Failed(_) => Permission.none
            }
        }

    def names: IO[List[String]] = entries.get.map(_.keys.toList.sorted)

    /** What each slug serves now, so a reload validates only what changed. */
    def serving: IO[Map[String, Dashboard.Validated]] =
      entries.get.flatMap(
        _.toList
          .traverse((slug, e) =>
            e.live.renderer.get.map(_.rendererOf.map(slug -> _.validated))
          )
          .map(_.flatten.toMap)
      )

    def live: IO[Map[String, LiveSlug]] =
      entries.get.map(_.view.mapValues(_.live).toMap)

    def changes: Stream[IO, Map[String, LiveSlug]] =
      entries.discrete.map(_.view.mapValues(_.live).toMap)

    /** The entity set the upstream subscription is narrowed to ([[HaFeed]]).
      * Live at both levels: the slug set, and each slug's renderer. Empty means
      * nothing is owed, not "unfiltered" (that is `None` one layer up).
      */
    def watchedEntities: Stream[IO, Set[String]] =
      changes.switchMap { slugs =>
        NonEmptyList.fromList(slugs.values.toList) match {
          case None       => Stream.emit(Set.empty[String])
          case Some(live) =>
            live
              .traverse(l =>
                l.renderer.map(
                  _.rendererOf.fold(Set.empty[String])(_.watchedEntities)
                )
              )
              .discrete
              .map(_.reduceLeft(_ ++ _))
        }
      }.changes

    /** A slug the entrypoint owns keeps its origin, so the next reload restores
      * it; a new one is [[Origin.Pushed]], out of [[applySite]]'s reach.
      */
    def installPushed(slug: String, state: RendererState): IO[Unit] =
      LiveSlug.of(state).flatMap { fresh =>
        entries
          .modify { es =>
            es.get(slug) match {
              case Some(existing) => (es, Some(existing.live))
              case None => (es + (slug -> Entry(fresh, Origin.Pushed)), None)
            }
          }
          .flatMap(_.traverse_(_.install(state)))
      }

    def setPreferred(slug: Option[String]): IO[Unit] = preferred.set(slug)

    /** Take the site's settings: a dashboard no reload rebuilds, a pushed one,
      * follows them too, or tightening the site's access would leave it open.
      */
    def settle(site: Site.Defaults, minifier: Minifier): IO[Unit] =
      defaults.set(Some(site)) *> serving.flatMap { live =>
        live.toList.sortBy(_._1).traverse_ { (slug, v) =>
          DashboardBuild
            .rejoin(v, site, minifier, live.values)
            .flatMap(now =>
              IO.unlessA(now eq v)(
                installPushed(slug, RendererState.Ready(Renderer(now)))
              )
            )
        }
      }

    /** Install what is new or changed, leave the unchanged alone, drop the
      * `FromSite` slugs the site no longer names.
      */
    def applySite(
        dashboards: List[(String, Either[String, Dashboard.Validated])],
        prefer: Option[String]
    ): IO[List[Change]] =
      for {
        _ <- setPreferred(prefer)
        current <- entries.get
        plan = planSite(current, dashboards)
        installs <- plan.installs.traverse { case (slug, result, change) =>
          val state = stateOf(result)
          val entry = Entry(_, Origin.FromSite(result.map(Content.of)))
          current.get(slug) match {
            case Some(existing) =>
              IO.pure((slug, entry(existing.live), state, change))
            case None =>
              LiveSlug.of(state).map(live => (slug, entry(live), state, change))
          }
        }
        _ <- entries.update { es =>
          installs.foldLeft(es -- plan.removals) {
            case (acc, (slug, e, _, _)) =>
              // A slug a concurrent push added keeps its live slug, rather than
              // having a fresh one swapped in under open connections.
              acc + (slug -> acc.get(slug).fold(e)(o => e.copy(live = o.live)))
          }
        }
        _ <- installs.traverse_ { case (_, entry, state, _) =>
          entry.live.install(state)
        }
      } yield installs.map(_._4) ++ plan.removals.toList.sorted.map(
        Change.Removed(_)
      )

    /** A site that will not evaluate: every `FromSite` slug shows `message`.
      * Membership is untouched, since the file no longer says what it is.
      */
    def failSite(message: String): IO[List[Change]] =
      entries.get.flatMap { current =>
        val broken = current.toList.sortBy(_._1).collect {
          case (slug, Entry(live, Origin.FromSite(was)))
              if was != Left(message) =>
            (
              slug,
              live,
              was.fold(
                _ => Change.Rebuilt(slug),
                _ => Change.Broke(slug, message)
              )
            )
        }
        entries.update(es =>
          broken.foldLeft(es) { case (acc, (slug, _, _)) =>
            acc.updatedWith(slug)(
              _.map(_.copy(origin = Origin.FromSite(Left(message))))
            )
          }
        ) *>
          broken
            .traverse_ { case (_, live, _) =>
              live.install(RendererState.Failed(message))
            }
            .as(broken.map(_._3))
      }

    def defaultSlug: IO[String] =
      (preferred.get, names).mapN(defaultSlugFor).map(_.getOrElse(fallback))

    /** The dashboards whose head's unpatchable part is `head`, by path:
      * `d/<slug>`, and `` for the default.
      */
    def navigable(head: String): IO[List[String]] =
      (entries.get, defaultSlug).flatMapN { (es, home) =>
        es.toList
          .flatTraverse((slug, e) =>
            e.live.renderer.get.map(
              _.rendererOf
                .filter(_.reloadHash == head)
                .toList
                .flatMap(_ =>
                  s"d/$slug" :: (if (slug == home) List("") else Nil)
                )
            )
          )
          .map(_.sorted)
      }
  }

  private[runtime] case class SitePlan(
      installs: List[(String, Either[String, Dashboard.Validated], Change)],
      removals: Set[String]
  )

  private[runtime] def planSite(
      current: Map[String, Entry],
      dashboards: List[(String, Either[String, Dashboard.Validated])]
  ): SitePlan = {
    val installs = dashboards.sortBy(_._1).flatMap { case (slug, result) =>
      val content = result.map(Content.of)
      current.get(slug) match {
        case Some(Entry(_, Origin.FromSite(was))) if was == content => None
        case Some(Entry(_, Origin.FromSite(was)))                   =>
          Some(
            (
              slug,
              result,
              (was, content) match {
                case (Left(_), Right(_))  => Change.Recovered(slug)
                case (_, Left(message))   => Change.Broke(slug, message)
                case (Right(_), Right(_)) => Change.Rebuilt(slug)
              }
            )
          )
        case Some(Entry(_, Origin.Pushed)) =>
          Some((slug, result, Change.Rebuilt(slug)))
        case None =>
          Some((slug, result, Change.Added(slug, content.left.toOption)))
      }
    }
    val named = dashboards.map(_._1).toSet
    val removals = current.collect {
      case (slug, Entry(_, Origin.FromSite(_))) if !named.contains(slug) => slug
    }.toSet
    SitePlan(installs, removals)
  }

  private[runtime] def stateOf(
      result: Either[String, Dashboard.Validated]
  ): RendererState = result match {
    case Right(validated) =>
      RendererState.Ready(Renderer(validated))
    case Left(message) => RendererState.Failed(message)
  }

  private[runtime] object LiveSite {
    def of(
        renderers: Map[String, SignallingRef[IO, RendererState]],
        content: Map[String, Either[String, Content]],
        defaultSlug: String,
        defaults: Option[Site.Defaults]
    ): IO[LiveSite] =
      for {
        seeded <- renderers.toList
          .traverse { case (slug, r) =>
            LiveSlug
              .create(r)
              .map(live =>
                slug -> Entry(
                  live,
                  // No seeded content: treated as pushed, so a reload installs
                  // over it rather than reclaiming it blind.
                  content.get(slug).fold(Origin.Pushed)(Origin.FromSite(_))
                )
              )
          }
          .map(_.toMap)
        entries <- SignallingRef[IO].of(seeded)
        preferred <- Ref[IO].of(Option(defaultSlug).filter(_.nonEmpty))
        siteDefaults <- Ref[IO].of(defaults)
      } yield new LiveSite(entries, preferred, siteDefaults, defaultSlug)
  }

  /** Membership only, never build status: a preferred dashboard that failed
    * shows its error page rather than bouncing `/` elsewhere.
    */
  private[runtime] def defaultSlugFor(
      preferred: Option[String],
      slugs: List[String]
  ): Option[String] =
    preferred
      .filter(slugs.contains)
      .orElse(Option.when(slugs.contains(DefaultSlug))(DefaultSlug))
      .orElse(slugs.sorted.headOption)

  /** Also the slug a boot with nothing to serve registers its failure under. */
  val DefaultSlug: String = "dashboard"

  /** The server with its dashboard steps running: with none, no session is rung
    * and the dashboard silently stops moving. `site` is the caller's, since the
    * reload path writes it.
    */
  private[runtime] def withSite(
      actions: ServiceCalls,
      stateStore: StateStore,
      site: LiveSite,
      sessions: Sessions,
      gate: AuthGate,
      assets: AssetCache,
      healthy: Signal[IO, Boolean],
      systemPkl: SystemPkl,
      dumpRefresh: Option[IO[DumpRefresh.Result]],
      windows: SessionWindows,
      tracer: Tracer[IO],
      loggerFactory: LoggerFactory[IO],
      meters: Meters,
      fetches: Option[FetchResolver],
      minifier: Minifier = Minifier.none
  ): Resource[IO, Server] =
    for {
      supervisor <- Supervisor[IO]
      server = new Server(
        actions,
        stateStore,
        site,
        sessions,
        gate,
        supervisor,
        assets,
        healthy,
        systemPkl,
        dumpRefresh,
        windows,
        tracer,
        loggerFactory,
        meters,
        fetches,
        minifier
      )
      _ <- server.dashboardSteps.compile.drain.background
      // Beside the ticks, so one slow answer holds up no other key's.
      _ <- fetches
        .traverse_(
          _.ticks(keys => supervisor.supervise(server.rolled(keys)).void)
        )
        .background
    } yield server

  /** Api, store and health all from one feed, so no caller can forget to
    * forward [[HaFeed.healthy]] and pin the banner off. [[ServerApp]] and
    * [[TestServer]] both come through here.
    */
  def fromFeed(
      feed: HaFeed,
      site: LiveSite,
      sessions: Sessions,
      gate: AuthGate,
      assets: AssetCache,
      systemPkl: SystemPkl,
      dumpRefresh: Option[IO[DumpRefresh.Result]],
      actions: HomeAssistantApi[IO] => ServiceCalls,
      tracer: Tracer[IO],
      loggerFactory: LoggerFactory[IO],
      meters: Meters,
      windows: SessionWindows,
      chart: Resource[IO, IO[ChartRenderer]],
      minifier: Minifier,
      historyClock: IO[java.time.Instant]
  ): Resource[IO, Server] =
    historyFetches(feed.api, chart, loggerFactory, historyClock)
      .flatMap(fetches =>
        withSite(
          actions(feed.api),
          feed.store,
          site,
          sessions,
          gate,
          assets,
          feed.healthy,
          systemPkl,
          dumpRefresh,
          windows,
          tracer = tracer,
          loggerFactory = loggerFactory,
          meters = meters,
          fetches = Some(fetches),
          minifier = minifier
        )
      )

  private def historyFetches(
      api: HomeAssistantApi[IO],
      charts: Resource[IO, IO[ChartRenderer]],
      loggerFactory: LoggerFactory[IO],
      clock: IO[java.time.Instant]
  ): Resource[IO, FetchResolver] =
    for {
      chart <- charts
      log = loggerFactory.getLoggerFromName("fh.view.history")
      history <- History
        .create(
          SeriesSource.fromApi(api),
          onFailure = (k, e) =>
            log.warn(e)(
              s"history of ${k.entityId} over ${k.window.key} could not " +
                "be fetched; its charts show their error until a retry"
            ),
          now = clock
        )
        .toResource
      resolver <- FetchResolver
        .create(
          history,
          chart.map(_.render),
          onFailure = (k, e) =>
            log.warn(e)(
              s"${Step.key(k.stage)} of ${k.question._2} failed; " +
                "it shows its error until a retry"
            )
        )
        .toResource
    } yield resolver

  /** The answers among `got` to `reads`, as the step holds them; a failed one
    * is the page's alone.
    */
  private def heldAnswers(
      reads: Set[SlotRead],
      got: FetchSnapshot
  ): Map[FetchRequest, HeldAnswer] =
    reads.iterator
      .filter(got.has)
      .map(r => r.fetch -> got.staged(r))
      .collect {
        case (q, s) if s.version != Staged.FailedVersion =>
          q -> HeldAnswer(s.value)
      }
      .toMap

  def dumpRefreshJson(result: DumpRefresh.Result): Json = {
    result match {
      case DumpRefresh.Unchanged =>
        Json.obj("status" -> Json.fromString("unchanged"))
      case DumpRefresh.Swapped(version, _) =>
        Json.obj(
          "status" -> Json.fromString("swapped"),
          "version" -> Json.fromString(version)
        )
      case DumpRefresh.Rejected(errors) =>
        Json.obj(
          "status" -> Json.fromString("rejected"),
          "errors" -> Json.fromValues(errors.map { case (slug, err) =>
            Json.obj(
              "slug" -> Json.fromString(slug),
              "error" -> Json.fromString(err)
            )
          })
        )
    }
  }

  /** What a document hands back on its first connect, as query params on the
    * `data-init` URL: **the first connect carries no view state** (`data-init`
    * fires from `<body>` before descendants' `data-signals` merge), so a
    * signals-only read renders the default tab. Signals win on a reconnect.
    */
  private[runtime] case class Restore(
      conn: String,
      // Without it the first connect repaints the body the document holds.
      cursor: Option[Cursor] = None
  ) {

    /** `&amp;`: this lands in an HTML attribute. */
    def query: String = {
      val params = cursor.toList.flatMap(c =>
        List(
          s"${cursorParam(ReloadHashSignal)}=${encode(c.reloadHash)}",
          s"${cursorParam(PatchHashSignal)}=${encode(c.patchHash)}",
          s"${cursorParam(SendSignal)}=${c.send.store}",
          s"${cursorParam(OwnSignal)}=${c.send.own}"
        )
      ) :+ s"$ConnSignal=${encode(conn)}"
      params.mkString("?", "&amp;", "")
    }

    private def encode(s: String): String =
      java.net.URLEncoder.encode(s, UTF_8)
  }

  /** The committed values a reconnect carries for this build's declarations,
    * looked up by exact name: a declarer id may itself contain `__`, so the
    * signal name cannot be parsed back. An empty one is no value, not a choice.
    * Untrusted; the caller checks them.
    */
  private[runtime] def carriedVars(
      req: Request[IO],
      renderer: Renderer
  ): Map[VarKey, String] =
    signalsOf(req).fold(Map.empty) { c =>
      val committed = pageCommitted(req, renderer).filter(_._2.nonEmpty)
      // A variable the URL names is read from the URL, as a load reads it:
      // after Back it leads the committed value, whose commit may have been
      // lost with the stream (OracleSuite: Press, Drop, Back, Forget).
      c.get[String](QuerySignal)
        .toOption
        .fold(committed) { q =>
          val inUrl = renderer.vars.inUrl
          committed.filterNot((k, _) => inUrl(k)) ++
            varChoicesOf(Query.unsafeFromString(q.stripPrefix("?"))).view
              .filterKeys(inUrl)
        }
    }

  /** Each declared variable's committed value as the page holds it, `''` for
    * none ([[VarGraph.committed]]).
    */
  private[runtime] def pageCommitted(
      req: Request[IO],
      renderer: Renderer
  ): Map[VarKey, String] =
    signalsOf(req).fold(Map.empty) { c =>
      renderer.vars.defaults.keys.toList.flatMap { key =>
        c.downField(key.committedSignal).as[String].toOption.map(key -> _)
      }.toMap
    }

  /** Where the page opened each variable a URL mirror compares to
    * ([[VarKey.initialValueSignal]]), which the SSE GET carries.
    */
  private[runtime] def carriedInitials(
      req: Request[IO],
      renderer: Renderer
  ): Map[VarKey, String] =
    signalsOf(req).fold(Map.empty) { c =>
      renderer.vars.mirroredInitials.toList.flatMap { key =>
        c.downField(key.initialValueSignal)
          .as[String]
          .toOption
          .filter(_.nonEmpty)
          .map(key -> _)
      }.toMap
    }

  /** Untrusted and not narrowed; the caller narrows to declarations. */
  def varChoicesOf(req: Request[IO]): Map[VarKey, String] =
    varChoicesOf(req.uri.query)

  private def varChoicesOf(query: Query): Map[VarKey, String] =
    query.params.toList
      .flatMap((k, v) => VarKey.fromParam(k).map(_ -> v))
      .toMap

  private[runtime] def awaitAnswers(
      pending: java.util.concurrent.CompletableFuture[FetchSnapshot]
  ): FetchSnapshot =
    try pending.join()
    catch {
      case e: java.util.concurrent.CompletionException =>
        throw Option(e.getCause).getOrElse(e)
    }

  /** On every page and stream. An nginx in front that gzips (`DOCS.md`, "Behind
    * your own nginx") otherwise holds a page's head until the whole page is in,
    * and a stream's events until its buffer fills: 2.5 s for five small ones.
    */
  private[runtime] val Unbuffered: Header.Raw =
    Header.Raw(CIString("X-Accel-Buffering"), "no")

  /** `X-Ingress-Path` as the page's `<base href>`. Attacker-suppliable on the
    * direct port and written into HTML, so anything but a strict safe path is
    * ignored, never escaped-and-trusted.
    */
  def ingressPrefixOf(req: Request[IO]): Option[String] =
    req.headers
      .get(CIString("X-Ingress-Path"))
      .map(_.head.value)
      .filter(IngressPathPattern.matches)

  // No `.` in the class, so no `..`.
  private val IngressPathPattern: scala.util.matching.Regex =
    "^(/[A-Za-z0-9_-]+)+$".r

  /** This server's base URL as the browser reached it: the OAuth `client_id`
    * and `redirect_uri` (issue #89), which HA checks share a host.
    *
    * `Host` is attacker-suppliable, which is acceptable only because the value
    * goes into a redirect back to the origin the request claimed. Never use it
    * to decide identity.
    */
  def baseUriOf(req: Request[IO]): Uri = {
    val scheme =
      req.headers
        .get(CIString("X-Forwarded-Proto"))
        .map(_.head.value)
        .orElse(req.uri.scheme.map(_.value))
        .getOrElse("http")
    val authority = req.headers
      .get(CIString("Host"))
      .map(_.head.value)
      .orElse(req.uri.authority.map(_.renderString))
      .getOrElse("localhost")
    val prefix = ingressPrefixOf(req).getOrElse("")
    Uri.unsafeFromString(s"$scheme://$authority$prefix")
  }

  /** Echoed in every action POST body so it finds its stream. Minted and seeded
    * by the document.
    */
  val ConnSignal: SignalId = SignalId.derived("conn")

  private[runtime] val WrongSlugMessage: String =
    "connection belongs to another dashboard"

  /** A press under a `conn` this process does not hold: the page's stream is
    * down or not yet back, and only the stream rebuilds the session.
    */
  private[runtime] val NotConnectedMessage: String =
    "Not connected — press again once the page has reconnected"

  /** What the page reloaded by a refused Back toasts once it is back. */
  private[runtime] val BackReloadedNotice: String =
    "The page was reloaded to follow Back"

  private def notServed(slug: String): FHError =
    FHError.notFound(s"no dashboard '$slug' is being served")

  /** A press on a page a dashboard edit has since replaced ([[swapAnswer]]). */
  private[runtime] val DashboardChangedMessage: String =
    "The dashboard changed — press again"

  /** What an action says about itself: the pressed control, written into the
    * action's URL when the page is rendered ([[Renderer]]'s `?node=`).
    */
  val NodeParam: String = "node"

  val ToastSignal: String = "_toast"

  /** Clears every pending ask when a non-200 arrived, whose body Datastar drops
    * unread, or a post never reached the server (`retries-failed`: a tap is
    * sent once), so no answer can come (ADR 0025). One rule on the shell, not
    * one per group. The stream's own failures (on `<body>`) are the banner's. A
    * dead stream does not clear them: it shows the banner, and the reconnect
    * restates every committed choice.
    *
    * `@setAll` peeks while it writes in the pinned bundle, so this neither
    * depends on every pending signal nor re-triggers itself. Busy signals are
    * not swept: the bundle clears them in a `finally`.
    */
  val PendingSweep: String =
    """data-on:datastar-fetch__document="(evt.detail.type === 'error' || evt.detail.type === 'retries-failed') && evt.detail.el !== document.body && @setAll('', {include:/__pending$/})""""

  /** An untrusted id that becomes a signal name. Real ids are `[A-Za-z0-9_]`,
    * so the check is exact.
    */
  private val IdClaim = "[A-Za-z0-9_]{1,128}".r

  private def idParam(req: Request[IO], name: String): Option[String] =
    req.uri.query.params.get(name).filter(IdClaim.matches)

  private[runtime] def actionSignals(
      req: Request[IO],
      message: String,
      pending: Option[String]
  ): Json = {
    val text = Json.fromString(message)
    Json.fromFields(
      idParam(req, NodeParam).map(id => s"_${id}__error" -> text).toList ++
        pending.map(_ -> Json.fromString("")) ++
        List(ToastSignal -> text)
    )
  }

  /** `_`-prefixed so the default filter keeps the cursor out of every request
    * but the SSE GET, which includes it back ([[SseInclude]]). Nested because
    * Datastar merges nested objects, so a live batch can patch only `send`.
    */
  val CursorSignal: SignalId = SignalId.derived("_cursor")

  val HaDownSignal: SignalId = SignalId.derived("_haDown")

  /** The page's URL query, which `datastar.ts` keeps current ([[carriedVars]]).
    */
  val QuerySignal: SignalId = SignalId.derived("_query")

  /** A held Back's token (`datastar.ts`): its post sends it as [[BackHeader]],
    * and a reconnect carries it.
    */
  val BackAskSignal: SignalId = SignalId.derived("_backAsk")

  /** The Back the server last answered: its history commit echoes the post's
    * token, and an opening the reconnect's, which answers a Back whose post was
    * lost. The page lets the Back land only if what it then shows is the Back's
    * entry (ADR 0005).
    */
  val BackSignal: SignalId = SignalId.derived("_back")

  val BackHeader: CIString = CIString("Fh-Back")

  /** The page's path, `d/<slug>` or `` for the default dashboard: what Back
    * compares the URL to, and what a session this process forgot opens.
    */
  val PathSignal: SignalId = SignalId.derived("_path")

  /** A navigate's pending ask: the path a press asked for (`core/tap.pkl`'s
    * `navAsk`), until the landing clears it, as a tab's pending choice (ADR
    * 0025). Not in [[SseInclude]]: a reconnect does not carry an ask.
    */
  val PathAskSignal: SignalId = SignalId.derived("_path__pending")

  /** Where this page can navigate to by repaint: the dashboards whose head's
    * unpatchable part is its own, by path. Read by `fhNavigate`, so a click
    * knows without a round trip; [[swap]] checks again.
    */
  val NavSignal: SignalId = SignalId.derived("_nav")

  /** The page's path as `_path` names it. */
  private[runtime] def pathOf(req: Request[IO]): String =
    req.pathInfo.renderString.stripPrefix("/")

  val VarShellId: String = "fh-vars"

  /** Every ask's clear in one effect: pending signals are client-only, so the
    * shell can hold them for every declarer, shown or not. Per dashboard, so a
    * navigation replaces it; `init` runs as it arrives
    * ([[Navigated.landedShell]]).
    */
  private[runtime] def varShell(
      keys: Iterable[VarKey],
      init: Option[String] = None
  ): String = {
    // An empty `data-effect` is an error in the bundle.
    val effect =
      if (keys.isEmpty) ""
      else
        keys.toList
          .sortBy(_.committedSignal)
          .map(_.pendingClear)
          .mkString(" data-effect=\"", "; ", "\"")
    val onInit = init.fold("")(js => s""" data-init="${escapeHtml(js)}"""")
    s"""<div id="$VarShellId" style="display:none"$effect$onInit></div>"""
  }

  /** Where the page opened each variable a URL mirror compares to. */
  private[runtime] def initialSeeds(
      renderer: Renderer,
      initialValues: Map[VarKey, String]
  ): Map[VarKey, String] =
    renderer.vars.mirroredInitials.toList.map { key =>
      key -> initialValues
        .get(key)
        .orElse(renderer.vars.defaults(key))
        .getOrElse("")
    }.toMap

  /** Back and Forward once the URL has moved: within the dashboard the URL's
    * query is posted, unless the page held the Back and posted it already
    * ([[heldBackCall]]); to another dashboard's URL, a navigation there that
    * pushes nothing.
    */
  private[runtime] val backCall: String =
    s"fhPath() === $$$PathSignal " +
      s"? fhHolds || @post('sse/history' + location.search, {retryMaxCount: 0}) " +
      s": fhNavigate(fhPath(), null, $$$ConnSignal, $$$NavSignal, true)"

  /** A Back `datastar.ts` holds: the entry's query is posted before the URL
    * moves, with the token the answer echoes.
    */
  private[runtime] val heldBackCall: String =
    s"@post('sse/history' + evt.detail, {retryMaxCount: 0, headers: {'$BackHeader': $$$BackAskSignal}})"

  /** The stream's state as the client sees it: 0 fine, 1 retrying, 2 gave up.
    * The offline banners (`theme.pkl`) and the slider and wheel read it.
    */
  val SseSignal: String = "_sse"

  /** Re-dispatched by `shell.ts` for the SSE stream's own fetch. Shared with
    * the TypeScript: rename one and the banner silently stops updating.
    */
  val StreamEvent: String = "fh-stream"

  /** The resume fields under [[CursorSignal]] (ADR 0011). A mismatched
    * `reloadHash` reloads, `patchHash` patches the head, and `send` and `own`,
    * the store's and the session's numbers the last send applied ended with,
    * decide what is owed ([[Opening.of]]).
    */
  val ReloadHashSignal: String = "reloadHash"
  val PatchHashSignal: String = "patchHash"
  val SendSignal: String = "send"
  val OwnSignal: String = "own"

  val PrevConnParam: String = "prev"

  /** A comment, so Datastar never sees it; the first element a test can await
    * to know the stream subscribed.
    */
  private[runtime] val recoverOpenMarker: SseFrame =
    SseFrame.comment("recover-open")

  /** `shell.ts`, inlined as a classic script: `fhConn` runs mid-body, so a
    * deferred module defines it too late. A missing resource fails hard —
    * without it a page looks fine and silently loses tab selection, session
    * handoff and scroll.
    */
  val ShellScript: String = FrontendAssets.content("shell")

  /** Datastar as the page loads it: the vendored bundle and our own attributes,
    * built into one module (`src/js/datastar.ts`).
    */
  val DatastarScript: String = FrontendAssets.url("datastar")

  /** Classic and inline for the same reason as [[ShellScript]]: it must run
    * before Datastar's deferred module.
    */
  val swRegisterCall: String =
    s"fhRegisterSw('${escapeJsString(PwaAssets.swUrl)}')"

  /** A separate `<script>` from the shell, so it still runs when the shell
    * failed to parse, and says so. The build guards this too
    * (`fh-assert-self-contained`); this catches what it cannot see.
    */
  private[runtime] def scrollCall(slug: String): String = {
    val id = escapeJsString(slug)
    s"if(window.fhScroll)fhScroll('$id');" +
      "else console.error('fh: the page shell did not run \\u2014 tab selection, " +
      "session handoff and scroll restore are all disabled on this page')"
  }

  val TitleId: String = "fh-title"

  private[runtime] def titleTag(title: Option[String], slug: String): String =
    s"""<title id="$TitleId">${escapeHtml(title.getOrElse(slug))}</title>"""

  /** What [[Renderer.patchHash]] covers in the head: the `fhHead` call, the
    * elements replaced by id (styles, title, banners), and the `fhScripts`
    * call.
    */
  private[runtime] final case class Head(
      sheets: Option[SseFrame],
      elements: String,
      scripts: Option[SseFrame]
  )

  /** Over `leaving`, the page's head as a navigation finds it, only the parts
    * that differ; all of them where it is unknown.
    */
  private[runtime] def head(
      renderer: Renderer,
      slug: String,
      rewrite: String => String,
      leaving: Option[Renderer] = None
  ): Head = {
    def moved[A](part: Renderer => A): Boolean =
      leaving.forall(part(_) != part(renderer))
    Head(
      Option.when(moved(headCall(_, rewrite)))(
        Datastar.script(headCall(renderer, rewrite))
      ),
      renderer.styleTags.zipWithIndex.collect {
        case (tag, i) if moved(_.styleTags(i)) => tag
      }.mkString + titleTag(renderer.title, slug) +
        (if (moved(_.bannersTag)) renderer.bannersTag else ""),
      Option.when(moved(_.scriptSet))(Datastar.script(renderer.scriptSet))
    )
  }

  /** The whole [[head]], patched rather than reloaded so a slider mid-drag and
    * the scroll position survive.
    */
  private[runtime] def headPatches(
      renderer: Renderer,
      slug: String,
      rewrite: String => String
  ): List[SseFrame] = {
    val h = head(renderer, slug, rewrite)
    h.sheets.toList ++ (Datastar.patchElements(h.elements) :: h.scripts.toList)
  }

  /** `fhHead`: the theme's links and theme-color, as served. */
  private[runtime] def headCall(
      renderer: Renderer,
      rewrite: String => String
  ): String = {
    def hrefs(xs: List[String]) =
      Json.fromValues(xs.map(h => Json.fromString(rewrite(h)))).noSpaces
    val colors = Json.fromValues(
      renderer.themeColors.map((m, c) =>
        Json.arr(Json.fromString(m), Json.fromString(c))
      )
    )
    s"fhHead(${hrefs(renderer.stylesheets)}, ${hrefs(renderer.deferredStylesheets)}, ${colors.noSpaces});"
  }

  val ReloadSignal: SignalId = SignalId.derived("_reload")

  /** End the stream when its dashboard's rule stops holding, with a reload last
    * (issue #89): a frozen page would go on showing the house to someone signed
    * out. A merge, not `interruptWhen`, so the reload is delivered before the
    * close.
    *
    * '''Interrupt what this returns, never `events`''': fs2 interruption is
    * scoped, the merge never learns the branch ended, and against
    * [[fh.view.auth.AuthGate]]'s `Stream.never` the body never ends.
    */
  private[runtime] def untilRevoked(allowed: Stream[IO, Boolean])(
      events: Stream[IO, SseFrame]
  ): Stream[IO, SseFrame] =
    events.mergeHaltBoth(allowed.find(!_).as(reloadPatch))

  private[runtime] val reloadPatch: SseFrame =
    Datastar.patchSignals(Map(ReloadSignal -> Json.True))

  /** `s` told to reload while `installed` is. */
  private[runtime] def reloaded(
      s: SessionState,
      installed: AnyRef
  ): Session.Step[Unit] =
    Session.Step(
      s.copy(painter = Painter.Reloading(installed)),
      List(reloadPatch),
      ()
    )

  /** What a stream's opening sent: `dashboard.stream.open`'s attributes. A
    * phone reopening the app resumes a stream rather than loading the page, so
    * `dashboard.page.walk` never sees what it costs.
    */
  private[runtime] final case class Opened(
      sent: Opening,
      frames: Int,
      bytes: Long
  ) {
    def attributes: List[Attribute[?]] =
      val how = sent match
        case Opening.Resume(_)       => List(Attribute("fh.opening", "resume"))
        case Opening.Repaint(reason) =>
          List(
            Attribute("fh.opening", "repaint"),
            Attribute("fh.repaint.reason", reason.toString)
          )
        case Opening.Reload => List(Attribute("fh.opening", "reload"))
      how ++ List(
        Attribute("fh.frames", frames.toLong),
        Attribute("fh.bytes", bytes)
      )
  }

  private[runtime] object Opened {
    def of(sent: Opening)(step: Session.Step[Unit]): Session.Step[Opened] =
      step.copy(answer =
        Opened(
          sent,
          step.frames.size,
          step.frames.map(_.bytes.size.toLong).sum
        )
      )
  }

  /** What a reconnecting browser claims its DOM holds. */
  private[runtime] case class Cursor(
      reloadHash: String,
      patchHash: String,
      send: Reached
  )

  /** One shape, not four lookups: a partial payload is a `Left` that
    * [[cursorAnomaly]] reports, rather than a silent fall-through to the
    * document's frozen params.
    */
  private val cursorDecoder: Decoder[Cursor] =
    Decoder.forProduct4[Cursor, String, String, Long, Long](
      ReloadHashSignal,
      PatchHashSignal,
      SendSignal,
      OwnSignal
    )((h, st, n, k) => Cursor(h, st, Reached(n, k)))

  /** A cursor that does not decode (a filter that dropped one of its fields, an
    * old page): the only symptom is a resume quietly larger than it should be,
    * forever. One dropped whole falls back to the document's params, which this
    * cannot see.
    */
  private[runtime] def cursorAnomaly(req: Request[IO]): Option[String] =
    signalsOf(req)
      .map(_.downField(CursorSignal))
      .filter(_.succeeded)
      .flatMap(_.as(using cursorDecoder).left.toOption)
      .map(f =>
        "reconnect carried a cursor that does not decode " +
          s"(${f.getMessage}) — resuming from the document's frozen params " +
          "instead. Check the client's filterSignals: the four cursor signals " +
          "must reach the SSE GET."
      )

  /** Signals first: the `data-init` params are frozen at page render, and
    * preferring them resumes from the original version forever.
    */
  private[runtime] def cursorOf(req: Request[IO]): Option[Cursor] =
    signalsOf(req)
      .flatMap(_.downField(CursorSignal).as(using cursorDecoder).toOption)
      .orElse(cursorFromQuery(req))

  private def cursorFromQuery(req: Request[IO]): Option[Cursor] = {
    val p = req.uri.query.params
    for {
      hash <- p.get(cursorParam(ReloadHashSignal))
      patchHash <- p.get(cursorParam(PatchHashSignal))
      send <- p.get(cursorParam(SendSignal)).flatMap(_.toLongOption)
      own <- p.get(cursorParam(OwnSignal)).flatMap(_.toLongOption)
    } yield Cursor(hash, patchHash, Reached(send, own))
  }

  private[runtime] def cursorParam(field: String): String =
    s"$CursorSignal.$field"

  /** Signals first, as in [[cursorOf]]. */
  private[runtime] def connOf(req: Request[IO]): Option[String] =
    signalsOf(req)
      .flatMap(_.get[String](ConnSignal).toOption)
      .orElse(req.uri.query.params.get(ConnSignal))
      .filter(_.nonEmpty)

  /** A held Back's post's token ([[BackHeader]]). */
  private[runtime] def backOf(req: Request[IO]): Option[String] =
    req.headers.get(BackHeader).map(_.head.value)

  /** The page's last Back token, which a reconnect carries. */
  private[runtime] def backAskOf(req: Request[IO]): String =
    signalsOf(req)
      .flatMap(_.get[String](BackAskSignal).toOption)
      .getOrElse("")

  private[runtime] def signalsOf(req: Request[IO]): Option[io.circe.ACursor] =
    req.uri.query.params
      .get("datastar")
      .flatMap(io.circe.parser.parse(_).toOption)
      .map(_.hcursor)

  /** Sent on connect and on a swap, where the hashes can change; live batches
    * send [[cursorPatch]] alone.
    */
  private def cursorValues(
      renderer: Renderer,
      send: Reached
  ): Map[SignalId, Json] =
    Map(
      CursorSignal -> Json.obj(
        ReloadHashSignal -> Json.fromString(renderer.reloadHash),
        PatchHashSignal -> Json.fromString(renderer.patchHash),
        SendSignal -> Json.fromLong(send.store),
        OwnSignal -> Json.fromLong(send.own)
      )
    )

  private[runtime] def cursorSignals(
      renderer: Renderer,
      send: Reached
  ): SseFrame =
    Datastar.patchSignals(cursorValues(renderer, send))

  /** A connect's last event: the cursor plus what only the server may assert
    * (ADR 0025) — HA's health, and the node variables, total so a choice this
    * session does not hold resets to the declared value — and every ask ended,
    * a held Back's included ([[BackSignal]]). What a connect does not commit
    * never will: a dead stream leaves an ask standing, and its commit is in
    * this event or was lost with a forgotten session.
    */
  private[runtime] def openingSignals(
      renderer: Renderer,
      chosen: Map[VarKey, String],
      send: Reached,
      haDown: Boolean,
      back: String = ""
  ): SseFrame = {
    val committed = renderer.vars.committed(chosen)
    Datastar.patchSignals(
      cursorValues(renderer, send) ++
        Map(
          HaDownSignal -> Json.fromBoolean(haDown),
          BackSignal -> Json.fromString(back)
        ) ++
        VarKey.committedSignals(committed) ++
        committed.keys.map(k => k.pendingSignal -> Json.fromString(""))
    )
  }

  /** A patch, so [[Patches.encode]] can merge it into the batch's own signal
    * frame.
    */
  private[runtime] def cursorPatch(send: Reached): Patch =
    Patch.Signals(Map(cursorJson(send)))

  private def cursorJson(send: Reached): (SignalId, Json) =
    CursorSignal -> Json.obj(
      SendSignal -> Json.fromLong(send.store),
      OwnSignal -> Json.fromLong(send.own)
    )

  /** A variable change's send: its patches, then the commit, which carries the
    * send's number when it patched, last so an echo of it says the panel
    * applied.
    */
  private[runtime] def commitFrames(
      patches: List[Addressed],
      send: Reached,
      committed: Map[VarKey, String],
      answer: Map[SignalId, Json]
  ): List[SseFrame] = {
    val last = VarKey.committedSignals(committed) ++
      Option.when(patches.nonEmpty)(cursorJson(send)) ++ answer
    Patches.encode(patches) ++
      Option.when(last.nonEmpty)(Datastar.patchSignals(last))
  }

  /** The tab's previous session, from `sessionStorage` (per tab, unlike a
    * cookie). A retirement notice, never an identity to adopt, so two tabs
    * never share a session.
    */
  private[runtime] def prevConnOf(req: Request[IO]): Option[String] =
    req.uri.query.params.get(PrevConnParam).filter(_.nonEmpty)

  /** Everything a reconnect tells the server; anything not named here is
    * invisible to it. The default exclude is neutralised (`(?!)`) because
    * include and exclude are ANDed.
    *
    * '''Declared before [[SseRetry]], which reads it''': a forward `val`
    * reference reads `null`. That shipped as `include:'null'`, and no reconnect
    * carried a cursor, `conn` or choice. [[cursorAnomaly]] cannot see it (an
    * empty store looks like a first connect); `ServerRoutesSuite` asserts the
    * served page.
    *
    * A committed node variable rides it, its pending ask does not: a session
    * this process forgot adopts the choices from it and from the URL's query
    * ([[carriedVars]]).
    */
  private[runtime] val SseInclude: String =
    s"^($ConnSignal$$|$QuerySignal$$|$BackAskSignal$$|$PathSignal$$|$CursorSignal\\.|${VarKey.SignalPrefix}(?!.*__pending$$))"

  /** `always`: the pinned bundle's default retries a dropped connection but not
    * a completed 200, and this stream should never end.
    *
    * The bundle counts retries over the page's whole life, successful
    * reconnects between them included, so its default of 10 would strand a wall
    * tablet at its 11th drop. At the longest wait (30 s) this many last three
    * days.
    */
  val SseRetry: String =
    s"{retry:'always',retryMaxCount:10000,filterSignals:{include:'$SseInclude',exclude:'(?!)'}}"

  /** `OutputStreamWriter`'s encoder flushes every 8 kB anyway. */
  private[runtime] val PageChunkBytes = 8192

  /** Ingress (nginx) and remote hops close a connection quiet for a minute, and
    * a reconnect costs 30-60x the ~15-byte comment. A comment never reaches
    * Datastar. Sent to LAN connections too (TODO2.md).
    */
  val KeepAliveInterval: FiniteDuration = 25.seconds

  /** How long a never-adopted session waits for its stream: a parse and a round
    * trip, and shorter than [[LingerWindow]] because an abandoned load (a burst
    * of reloads) is the common case.
    */
  val AdoptionWindow: FiniteDuration = 10.seconds

  /** How long a returning client is told only what moved: a phone waking, a
    * lid, a wifi handover. Too short costs a fatter first patch, and a tap in
    * that window is refused until the stream is back (ADR 0024).
    */
  val LingerWindow: FiniteDuration = 2.minutes

  /** The least time between a pull that sent something and the session's next
    * doorbell pull ([[paced]]). Off until a value is chosen from measurement.
    */
  val SendGap: FiniteDuration = Duration.Zero

  /** A parameter so a suite can watch a reap without waiting out the real
    * windows.
    */
  final case class SessionWindows(
      adoption: FiniteDuration,
      linger: FiniteDuration,
      gap: FiniteDuration
  )
  object SessionWindows {
    val default: SessionWindows =
      SessionWindows(AdoptionWindow, LingerWindow, SendGap)
  }

  /** A session's doorbell pulls: one per ring, waiting for the client to take
    * what the last one sent (`drained`), then `gap` after one that sent
    * something, so whatever rings in between folds into the next pull. A
    * variable change runs outside it, unpaced, and takes what waits with it.
    */
  private[runtime] def paced(
      rings: Stream[IO, ?],
      gap: FiniteDuration
  )(pull: IO[List[SseFrame]], drained: IO[Unit]): Stream[IO, Nothing] =
    rings
      .evalMap(_ =>
        pull.flatMap(sent =>
          drained *> IO.whenA(sent.nonEmpty && gap > Duration.Zero)(
            IO.sleep(gap)
          )
        )
      )
      .drain

  private[runtime] val keepAliveComment: SseFrame =
    SseFrame.comment("keepalive")

  // Backslash first, or its own escapes are escaped.
  private[runtime] def escapeJsString(s: String): String =
    s.replace("\\", "\\\\").replace("'", "\\'")

  // Ampersand first, or the entities are double-escaped.
  def escapeHtml(s: String): String =
    s.replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&#39;")

  /** `tapMod.post`'s body: the page's `conn`, which only a choice reads, and
    * what the press posts and saw.
    */
  final case class CallBody(
      conn: Option[String],
      posted: JsonObject,
      seen: JsonObject
  )

  def callBody(body: String): Either[String, CallBody] =
    if (body.isBlank)
      Right(CallBody(None, JsonObject.empty, JsonObject.empty))
    else
      io.circe.parser
        .parse(body)
        .toOption
        .flatMap(_.asObject)
        .toRight("the call's body is not a JSON object")
        .flatMap { o =>
          def part(k: String) = o(k).fold(Right(JsonObject.empty))(
            _.asObject.toRight(s"the call's $k is not an object")
          )
          val c = Json.fromJsonObject(o).hcursor
          (part("posted"), part("seen")).mapN(
            CallBody(
              c.get[String](ConnSignal).toOption.filter(_.nonEmpty),
              _,
              _
            )
          )
        }

  /** Each posted value decoded as the source reading it declares, exactly the
    * keys the call reads: the one client input that reaches HA.
    */
  def postedValues(
      decl: CallDecl,
      posted: JsonObject
  ): Either[String, Map[String, Any]] = {
    val declared = decl.all
      .flatMap(_.all)
      .map(_.source)
      .collect { case Value.Posted(k, t) => k -> t }
      .toMap
    def as(t: ValueType, j: Json): Option[Any] = t match
      case ValueType.Int      => j.asNumber.flatMap(_.toLong)
      case ValueType.Real     => j.asNumber.map(_.toDouble)
      case ValueType.Bool     => j.asBoolean
      case ValueType.List(of) =>
        j.asArray.flatMap(_.toList.traverse(as(of, _)))
      case _ => j.asString
    posted.keys.find(!declared.contains(_)) match
      case Some(k) =>
        Left(s"the press posted '$k', which the call does not read")
      case None =>
        declared.toList
          .sortBy(_._1)
          .traverse { (k, t) =>
            posted(k)
              .toRight(s"the press posted no '$k'")
              .flatMap(j =>
                as(t, j)
                  .toRight(s"the posted '$k' is not ${t.name}: ${j.noSpaces}")
              )
              .map(k -> _)
          }
          .map(_.toMap)
  }

  /** Why the press is refused, if the page showed a field other than it is now:
    * the fields it posts must be exactly the ones the node sees.
    */
  def seenRefusal(
      now: List[(CallField, SlotValue)],
      seen: JsonObject
  ): Option[String] = {
    val shown: Map[String, Json] =
      seen.toList.flatMap {
        case ("data", d) =>
          d.asObject.toList
            .flatMap(_.toList)
            .map((k, v) => CallField.Data(k).name -> v)
        case (k, v) => List(k -> v)
      }.toMap
    val expected = now.map((f, v) => f.name -> v).toMap
    shown.keys.toList.sorted.find(!expected.contains(_)) match
      case Some(k) => Some(s"$k: not something this control shows")
      case None    =>
        now.collectFirst {
          case (f, _) if !shown.contains(f.name) =>
            s"${f.name}: not shown"
          case (f, v) if shown(f.name) != SlotValue.json(v) =>
            s"${f.name}: ${shown(f.name).noSpaces} shown, ${SlotValue.json(v).noSpaces} now"
        }
  }

  /** A field's value as HA takes it. */
  def json(v: Any): Json = v match
    case s: String       => Json.fromString(s)
    case b: Boolean      => Json.fromBoolean(b)
    case n: Long         => Json.fromLong(n)
    case n: Int          => Json.fromInt(n)
    case d: Double       => Json.fromDoubleOrString(d)
    case xs: Iterable[?] => Json.fromValues(xs.map(json))
    case other           => Json.fromString(Steps.text(other))
}
