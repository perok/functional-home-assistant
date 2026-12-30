package fh.view.runtime.http

import cats.effect.IO
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.runtime.render.Renderer
import fh.view.runtime.session.{LiveSite, RendererState, Snapshots}
import fh.view.telemetry.Diagnostics
import fh.view.build.{
  CardPlaces,
  DashboardBuild,
  DumpRefresh,
  Minifier,
  PlacedIslands,
  Site
}
import fh.view.FHError
import fh.view.auth.{AuthGate, Requirement}
import fh.view.model.{Dashboard, NodeId}
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.typelevel.log4cats.SelfAwareStructuredLogger

import scala.concurrent.duration.FiniteDuration

/** What only an admin may ask of the running server, the editor's own routes
  * apart ([[EditorRoutes]]).
  */
private[runtime] final class AdminRoutes(
    gate: AuthGate,
    site: LiveSite,
    snapshots: Snapshots,
    dumpRefresh: Option[IO[DumpRefresh.Result]],
    minifier: Minifier,
    supervisor: Supervisor[IO],
    answerWithin: FiniteDuration,
    logger: SelfAwareStructuredLogger[IO]
) {

  val routes: HttpRoutes[IO] = AuthGate.require(gate, Requirement.Admin) {
    case GET -> Root / "edit" / "node" / slug / id / "debug" =>
      nodeDebug(slug, id)

    case GET -> Root / "edit" / "node" / slug / id / "source" =>
      site
        .placeOf(slug, NodeId.derived(id))
        .flatMap(
          _.fold(NotFound())((card, place) =>
            Ok(place.asJson.deepMerge(AdminRoutes.cardJson(card)))
          )
        )

    case req @ GET -> Root / "edit" / "card" =>
      List("line", "column")
        .traverse(req.params.get(_).flatMap(_.toIntOption))
        .zip(req.params.get("file"))
        .collect { case (List(line, column), file) =>
          CardPlaces.Item(file, line, column)
        }
        .flatTraverse(site.cardAt)
        .flatMap(
          _.fold(NotFound())(card => Ok(AdminRoutes.cardJson(card)))
        )

    // The body is the wire JSON the Pkl layer emits (ADR 0010, persona 4).
    case req @ POST -> Root / "system" / "push" / slug =>
      pushResponse(slug, req)

    case GET -> Root / "system" / "diagnostics" =>
      Diagnostics.report().flatMap(Ok(_))

    // Separate from the report: a thread dump pauses every thread.
    case GET -> Root / "system" / "diagnostics" / "threads" =>
      Diagnostics.threadDump.flatMap(plainText)

    case GET -> Root / "system" / "diagnostics" / "fibers" =>
      Diagnostics.fiberDump.flatMap(plainText)

    case POST -> Root / "system" / "dump" / "refresh" =>
      dumpRefresh match {
        case None         => NotFound()
        case Some(action) =>
          // It waits for Home Assistant to have started, which is minutes, and
          // a proxy gives up on an answer long before.
          supervisor
            .supervise(
              action.onError(logger.error(_)("asked-for dump refresh failed"))
            )
            .flatMap(
              _.joinWithNever
                .map(AdminRoutes.dumpRefreshJson)
                .timeoutTo(answerWithin, IO.pure(AdminRoutes.RefreshGoesOn))
            )
            .flatMap(Ok(_))
      }
  }

  // Declared: as octet-stream a browser downloads the dump instead of showing
  // it.
  private def plainText(body: String): IO[Response[IO]] =
    Ok(body).map(_.withContentType(`Content-Type`(MediaType.text.plain)))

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
      RendererState.Ready(Renderer(validated))
    ) *> site.forgetPlaces(validated.dashboard.slug)

  /** The live state of every entity a node binds, for the editor preview's
    * overlay. An unknown node is `[]`.
    */
  private def nodeDebug(slug: String, id: String): IO[Response[IO]] =
    site.rendererFor(slug).flatMap {
      case None           => NotFound()
      case Some(renderer) => nodeDebugJson(slug, renderer, id)
    }

  private def nodeDebugJson(
      slug: String,
      renderer: Renderer,
      id: String
  ): IO[Response[IO]] =
    snapshots
      .snapshotOf(slug, renderer)
      .flatMap(snap =>
        snapshots
          .decided(renderer, snap)(
            renderer.entitiesForNode(NodeId.derived(id), _)
          )
          .map((entities, _) => snap.states -> entities)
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
    * URL's name wins over the body's. A pushed site names its own islands and
    * is all-or-nothing.
    */
  private def pushResponse(slug: String, req: Request[IO]): IO[Response[IO]] =
    FHError.answered(
      req.bodyText.compile.string
        .map(io.circe.parser.parse)
        .flatMap {
          case Left(err) =>
            BadRequest(s"push body is not JSON: ${err.getMessage}")
          case Right(json)
              if json.asObject.exists(_.contains(Site.IslandsKey)) =>
            pushSite(json)
          case Right(json) =>
            (site.defaults.get, site.serving, site.placesWith(slug))
              .flatMapN((defaults, serving, places) =>
                DashboardBuild.decode(
                  json,
                  defaults,
                  slug = Some(slug),
                  minifier = minifier,
                  serving = serving.values,
                  placed = d =>
                    PlacedIslands(
                      serving
                        .map((name, v) => name -> Right(v.dashboard))
                        .updated(slug, Right(d)),
                      places
                    ).alone(slug)
                )
              )
              .flatTap(push)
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
        site.islands.collect { case (slug, Left(err)) =>
          s"${Dashboard.called(slug)}: $err"
        } match {
          case Nil =>
            val ready = site.islands.collect { case (slug, Right(v)) =>
              slug -> v
            }
            ready.traverse_ { case (_, v) => push(v) } *>
              this.site.place(site.paths) *>
              this.site.settle(site.defaults, minifier) *>
              Ok(
                s"pushed the site and ${ready.size - 1} island(s): " +
                  site.slugs.tail.mkString(", ")
              )
          case errors =>
            BadRequest(
              s"site push rejected (${errors.size} island(s) failed):\n" +
                errors.mkString("\n")
            )
        }
      }
}

private[runtime] object AdminRoutes {

  private def cardJson(card: NodeId): Json =
    Json.obj("card" -> Json.fromString(card))

  private val RefreshGoesOn: Json =
    Json.obj("status" -> Json.fromString("waiting"))

  def dumpRefreshJson(result: DumpRefresh.Result): Json = {
    result match {
      case DumpRefresh.Unchanged =>
        Json.obj("status" -> Json.fromString("unchanged"))
      case DumpRefresh.Swapped(version, _, _) =>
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
}
