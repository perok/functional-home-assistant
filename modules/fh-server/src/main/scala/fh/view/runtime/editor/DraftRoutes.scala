package fh.view.runtime.editor

import cats.effect.kernel.Ref
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.auth.{AuthGate, Requirement}
import fh.view.build.CardPlaces
import fh.view.model.{NodeId, PagePath}
import fh.view.runtime.http.Server
import fh.view.runtime.session.LiveSite
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

/** `/edit`'s preview: the site with what the author has not saved ([[Draft]]).
  * One belongs to one open editor, and lasts as long as the stream that page
  * keeps open.
  */
private[runtime] final class DraftRoutes(
    gate: AuthGate,
    open: Resource[IO, Draft],
    pagesOf: (String, LiveSite) => Resource[IO, HttpRoutes[IO]]
) {

  private final case class Opened(draft: Draft, pages: HttpRoutes[IO])

  private val drafts = Ref.unsafe[IO, Map[String, Opened]](Map.empty)

  val routes: HttpRoutes[IO] = AuthGate.require(gate, Requirement.Admin) {
    // First its name, then why the unsaved text does not build, at each change.
    case req @ GET -> Root / "edit" / "draft" =>
      Ok(EditorRoutes.told(gate, req)(Stream.resource(opened).flatMap { d =>
        Stream.emit(Json.obj("id" -> d.id.asJson)) ++
          d.problem.map(why => Json.obj("problem" -> why.asJson))
      }))

    // The whole of what is unsaved, by file.
    case req @ PUT -> Root / "edit" / "draft" / id =>
      drafted(id)(at =>
        req
          .asJsonDecode[Map[String, String]]
          .flatMap(at.draft.write) *> NoContent()
      )

    // Once the preview has what was last sent: whether that builds.
    case GET -> Root / "edit" / "draft" / id / "settled" =>
      drafted(id)(
        _.draft.settled.flatMap(builds =>
          Ok(Json.obj("builds" -> builds.asJson))
        )
      )

    case GET -> Root / "edit" / "draft" / id / "catalogue" =>
      drafted(id)(_.draft.catalogue.flatMap(Ok(_)))

    case GET -> Root / "edit" / "draft" / id / "catalogue" / "kept" =>
      drafted(id)(
        _.draft.catalogueKept.flatMap(kept =>
          Ok(
            Json.obj(
              "catalogue" -> kept.last.asJson,
              "holds" -> kept.holds.asJson
            )
          )
        )
      )

    case req @ _ -> "edit" /: "draft" /: id /: rest =>
      drafted(id)(served(_, req, rest))
  }

  private def opened: Resource[IO, Draft] =
    for {
      d <- open
      pages <- pagesOf(d.id, d.shown)
      _ <- Resource.make(drafts.update(_.updated(d.id, Opened(d, pages))))(_ =>
        drafts.update(_ - d.id)
      )
    } yield d

  private def drafted(id: String)(
      f: Opened => IO[Response[IO]]
  ): IO[Response[IO]] =
    drafts.get.map(_.get(id)).flatMap(_.fold(NotFound())(f))

  /** The draft's own server under a base of its own, as behind ingress: a
    * page's links are relative to it.
    */
  private def served(
      opened: Opened,
      req: Request[IO],
      rest: Uri.Path
  ): IO[Response[IO]] = {
    import opened.{draft, pages}
    val base =
      s"${Server.ingressPrefixOf(req).getOrElse("")}/edit/draft/${draft.id}"
    val inner = req
      .withUri(req.uri.withPath(rest.toAbsolute))
      .putHeaders(Header.Raw(CIString("X-Ingress-Path"), base))
    (req.method, rest.segments.map(_.decoded()).toList) match {
      case (GET, List("edit", "node", slug, card, "source")) =>
        draft.shown
          .placeOf(slug, NodeId.derived(card))
          .flatMap(
            _.fold(NotFound())((card, place) =>
              Ok(place.asJson.deepMerge(DraftRoutes.cardJson(card)))
            )
          )
      case (GET, List("edit", "card"))                  => cardAt(draft, req)
      case (GET, List("edit", EditorRoutes.OverlayCss)) =>
        StaticFile
          .fromResource(s"/editor/${EditorRoutes.OverlayCss}", Some(req))
          .getOrElseF(NotFound())
      case (GET, Nil)         => page(opened, PagePath.default, inner)
      case (GET, "d" :: keys) => page(opened, PagePath(keys), inner)
      case _                  => pages.orNotFound(inner)
    }
  }

  /** The card that is an item of a list in the text. */
  private def cardAt(draft: Draft, req: Request[IO]): IO[Response[IO]] =
    List("line", "column")
      .traverse(req.params.get(_).flatMap(_.toIntOption))
      .zip(req.params.get("file"))
      .collect { case (List(line, column), file) =>
        CardPlaces.Item(file, line, column)
      }
      .flatTraverse(draft.shown.cardAt)
      .flatMap(_.fold(NotFound())(card => Ok(DraftRoutes.cardJson(card))))

  /** Always with the overlay: a link in the page does not ask for it. */
  private def page(
      at: Opened,
      path: PagePath,
      req: Request[IO]
  ): IO[Response[IO]] =
    at.draft.show(path) *>
      at.pages.orNotFound(
        req.withUri(req.uri.withQueryParam("edit", "1"))
      )
}

private object DraftRoutes {

  private def cardJson(card: NodeId): Json =
    Json.obj("card" -> Json.fromString(card))
}
