package fh.view.runtime.editor

import cats.effect.kernel.Ref
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.auth.{AuthGate, Requirement}
import fh.view.build.CardPlaces
import fh.view.model.{NodeId, PagePath}
import fh.view.runtime.http.Server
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
    open: Resource[IO, Draft]
) {

  private val drafts = Ref.unsafe[IO, Map[String, Draft]](Map.empty)

  val routes: HttpRoutes[IO] = AuthGate.require(gate, Requirement.Admin) {
    // First its name, then why the unsaved text does not build, at each change.
    case req @ GET -> Root / "edit" / "draft" =>
      Ok(EditorRoutes.told(gate, req)(Stream.resource(opened).flatMap { d =>
        Stream.emit(Json.obj("id" -> d.id.asJson)) ++
          d.problem.map(why => Json.obj("problem" -> why.asJson))
      }))

    // The whole of what is unsaved, by file.
    case req @ PUT -> Root / "edit" / "draft" / id =>
      drafted(id)(draft =>
        req
          .asJsonDecode[Map[String, String]]
          .flatMap(draft.write) *> NoContent()
      )

    // Once the preview has what was last sent: whether that builds.
    case GET -> Root / "edit" / "draft" / id / "settled" =>
      drafted(id)(
        _.settled.flatMap(builds => Ok(Json.obj("builds" -> builds.asJson)))
      )

    case req @ _ -> "edit" /: "draft" /: id /: rest =>
      drafted(id)(served(_, req, rest))
  }

  private def opened: Resource[IO, Draft] =
    open.flatTap(d =>
      Resource.make(drafts.update(_.updated(d.id, d)))(_ =>
        drafts.update(_ - d.id)
      )
    )

  private def drafted(id: String)(
      f: Draft => IO[Response[IO]]
  ): IO[Response[IO]] =
    drafts.get.map(_.get(id)).flatMap(_.fold(NotFound())(f))

  /** The draft's own server under a base of its own, as behind ingress: a
    * page's links are relative to it.
    */
  private def served(
      draft: Draft,
      req: Request[IO],
      rest: Uri.Path
  ): IO[Response[IO]] = {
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
      case (GET, Nil)         => page(draft, PagePath.default, inner)
      case (GET, "d" :: keys) => page(draft, PagePath(keys), inner)
      case _                  => draft.routes.orNotFound(inner)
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
      draft: Draft,
      path: PagePath,
      req: Request[IO]
  ): IO[Response[IO]] =
    draft.show(path) *>
      draft.routes.orNotFound(
        req.withUri(req.uri.withQueryParam("edit", "1"))
      )
}

private object DraftRoutes {

  private def cardJson(card: NodeId): Json =
    Json.obj("card" -> Json.fromString(card))
}
