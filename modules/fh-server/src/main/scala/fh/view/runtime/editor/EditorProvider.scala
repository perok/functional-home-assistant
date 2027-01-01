package fh.view.runtime.editor

import cats.effect.{IO, Ref, Resource}
import fh.view.build.{CardPlaces, PklDraft}
import fh.view.model.{Access, NodeId}
import fh.view.fetch.{Answer, FetchKey, Provider}
import fs2.Stream
import fs2.concurrent.Signal
import cats.syntax.all.*
import fh.view.FHError
import fh.view.runtime.session.LiveSite
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*

import scala.concurrent.duration.*

/** What a page asks about its viewer's unsaved text, and does to it, of a
  * [[Draft]] of its own (ADR 0037). An answer that moves is told of once:
  * whoever still shows it asks again (ADR 0031). It serves the preview and the
  * language server beside.
  */
private[view] object EditorProvider
    extends Provider[EditorProvider.Needs, EditorProvider.Opened] {

  final case class Needs(
      draft: Resource[IO, Draft],
      pagesOf: Draft => Resource[IO, Preview.Pages],
      workspace: os.Path,
      site: LiveSite,
      languageServer: Option[LanguageServer]
  )

  final class Opened(
      val address: String,
      val needs: Needs,
      val draft: Draft,
      val pages: Preview.Pages,
      val files: EditorFiles,
      val texts: EditorCommands,
      val build: Told,
      val listed: Told
  )

  val name = "editor"

  val access: Access = Access.Admin

  def start(needs: Needs, host: Provider.Host): Resource[IO, Opened] = {
    val files = EditorFiles(needs.workspace)
    for {
      draft <- needs.draft
      pages <- needs.pagesOf(draft)
      build <- draft.build
      listed <- listing(
        files,
        needs.site,
        needs.languageServer.as(s"${host.address}/$Lsp")
      )
      ofBuild <- telling(build, host.rolled)
      ofFiles <- telling(listed, host.rolled)
    } yield Opened(
      host.address,
      needs,
      draft,
      pages,
      files,
      EditorCommands(needs.workspace),
      ofBuild,
      ofFiles
    )
  }

  override val fetches: List[Provider.Fetch[Opened]] = List(
    // Which draft it is, and why neither the site nor its text is built.
    Provider.Fetch(
      "build",
      (e, keys) =>
        e.build(keys)
          .map(b =>
            b.copy(data =
              b.data.deepMerge(Json.obj("draft" -> e.address.asJson))
            )
          )
    ),
    Provider.Fetch("files", (e, keys) => e.listed(keys))
  )

  /** None waits for a build, since a card's presses are one at a time: the
    * fetch `build` tells of one that ended.
    */
  override val commands: List[Provider.Command[Opened]] = List(
    Provider.Command("open")((e: Opened, f: Named) =>
      e.files
        .text(f.segments)
        .map(_.fold(Json.Null)(t => Json.obj("text" -> t.asJson)))
    ),
    Provider.Command("save")((e: Opened, s: Saving) =>
      e.files
        .save(Named(s.file).segments, s.text, s.replaces)
        .flatMap(
          _.liftTo[IO](FHError(403, "that is no file the editor may write"))
        )
        .map(_.fold(now => Json.obj("now" -> now.asJson), _.asJson))
    ),
    Provider.Command("cards")((e: Opened, _: Json) => e.draft.cards),
    Provider.Command("write")((e: Opened, w: Written) =>
      e.draft.write(w.files).map(n => Json.obj("number" -> n.asJson))
    ),
    Provider.Command("pick")((e: Opened, p: Picked) =>
      e.draft
        .placeOf(p.slug, NodeId.derived(p.node), p.built)
        .map(
          _.fold(Json.Null)((card, place) =>
            place.asJson.deepMerge(cardJson(card))
          )
        )
    ),
    Provider.Command("find")((e: Opened, at: CardPlaces.Item) =>
      e.draft.shown.cardAt(at).map(_.fold(Json.Null)(cardJson))
    )
  ) ++ EditorCommands.all.map(_.in(_.texts))

  override val serves: Option[Opened => Provider.Serving] = Some(e =>
    wsb =>
      HttpRoutes.of[IO] { case GET -> Root / Lsp =>
        e.needs.languageServer.fold(NotFound())(
          LspBridge.wsResponse(wsb, _, e.needs.workspace)
        )
      } <+> Preview.routes(e.draft, e.pages)
  )

  private val Lsp = "lsp"

  /** Again once what is served has moved, which a save or another program's
    * does.
    */
  private def listing(
      files: EditorFiles,
      site: LiveSite,
      languageServer: Option[String]
  ): Resource[IO, Signal[IO, Answer]] =
    (Stream.unit ++ site.moves.debounce(Settled))
      .evalMap(_ => (files.list, site.defaultPath, site.paths).tupled)
      .map((sources, home, pages) =>
        Json.obj(
          "files" -> sources.asJson,
          "home" -> home.text.asJson,
          "pages" -> pages.map(_.text).asJson,
          "languageServer" -> languageServer.asJson
        )
      )
      .changes
      .zipWithIndex
      .map((listed, n) => Answer(n, listed))
      .hold1Resource

  /** A reload installs its islands one by one. */
  private val Settled: FiniteDuration = 200.millis

  private final case class Named(file: String) derives Decoder {
    def segments: List[String] = file.split("/", -1).toList
  }

  /** `replaces`: the text of the file as the editor last had it. */
  private final case class Saving(file: String, text: String, replaces: String)
      derives Decoder

  private def cardJson(card: NodeId): Json =
    Json.obj("card" -> Json.fromString(card))

  private final case class Written(files: PklDraft.Sources) derives Decoder

  /** A node of the island `slug`, as the preview had it ([[Draft.placeOf]]). */
  private final case class Picked(slug: String, node: String, built: Long)
      derives Decoder

  /** An answer, for keys that are told of once it next moves. */
  type Told = Iterable[FetchKey] => IO[Answer]

  private def telling(
      answer: Signal[IO, Answer],
      rolled: List[FetchKey] => IO[Unit]
  ): Resource[IO, Told] =
    for {
      asked <- Ref[IO].of(Set.empty[FetchKey]).toResource
      // Not `discrete`, which starts with the answer there is: begun after the
      // first question, it would tell of one that has not moved.
      now <- answer.getAndDiscreteUpdates
      _ <- now._2
        .evalMap(_ => asked.getAndSet(Set.empty))
        .filter(_.nonEmpty)
        .evalMap(keys => rolled(keys.toList))
        .compile
        .drain
        .background
      // Before the answer is read, or a change in between is told to nobody.
    } yield keys => asked.update(_ ++ keys) *> answer.get
}
