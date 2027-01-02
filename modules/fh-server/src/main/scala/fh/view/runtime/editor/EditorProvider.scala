package fh.view.runtime.editor

import cats.effect.{IO, Resource}
import fh.view.build.{CardPlaces, PklDraft}
import fh.view.model.{Access, Gives, NodeId}
import fh.view.fetch.{Answer, Lives, Provider}
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.runtime.session.LiveSite
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.{HttpRoutes, Request, Response, Status}
import org.http4s.dsl.io.*
import org.http4s.headers.{Connection, Upgrade, `Sec-WebSocket-Key`}
import org.typelevel.log4cats.LoggerFactory

import scala.concurrent.duration.*

/** What a page asks about its viewer's unsaved text, and does to it, of a
  * [[Draft]] of its own (ADR 0037). It serves the preview and the language
  * server beside.
  */
private[view] object EditorProvider
    extends Provider[EditorProvider.Needs, EditorProvider.Opened] {

  final case class Needs(
      draft: Resource[IO, Draft],
      pagesOf: Draft => Resource[IO, Preview.Pages],
      workspace: os.Path,
      site: LiveSite,
      languageServer: Option[LanguageServer],
      loggerFactory: LoggerFactory[IO]
  )

  final class Opened(
      val address: String,
      val needs: Needs,
      val draft: Draft,
      val pages: Preview.Pages,
      val files: EditorFiles,
      val texts: EditorCommands,
      val build: Signal[IO, (Json, Long)],
      val listed: Signal[IO, (Json, Long)],
      val relist: IO[Unit],
      // Once: the page tries again for as long as it is open.
      val tellBlocked: IO[Unit]
  )

  val name = "editor"

  val access: Access = Access.Admin

  val lives: Lives = Lives.WithSession

  def start(needs: Needs, address: String): Resource[IO, Opened] = {
    val files = EditorFiles(needs.workspace)
    for {
      draft <- needs.draft
      pages <- needs.pagesOf(draft)
      build <- draft.build
      deleted <- SignallingRef[IO].of(0).toResource
      listed <- listing(
        files,
        deleted.discrete.void,
        needs.site,
        needs.languageServer.as(s"$address/$Lsp")
      )
      tellBlocked <- needs.loggerFactory
        .getLoggerFromName("fh.view.runtime.editor.EditorProvider")
        .warn(Blocked)
        .memoize
        .toResource
    } yield Opened(
      address,
      needs,
      draft,
      pages,
      files,
      EditorCommands(needs.workspace),
      build,
      listed,
      deleted.update(_ + 1),
      tellBlocked
    )
  }

  override val fetches: List[Provider.Fetch[Opened]] = List(
    // Which draft it is, and why neither the site nor its text is built.
    Provider.Fetch("build", Gives.Json)((e: Opened, _: Unit) =>
      Answer
        .of(e.build)
        .map(b =>
          b.copy(data = b.data.deepMerge(Json.obj("draft" -> e.address.asJson)))
        )
    ),
    Provider.Fetch("files", Gives.Json)((e: Opened, _: Unit) =>
      Answer.of(e.listed)
    )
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
    Provider.Command("delete")((e: Opened, f: Named) =>
      e.files
        .delete(f.segments)
        .flatMap(
          _.liftTo[IO](FHError(403, "that is no file the editor may delete"))
        )
        .flatMap(kept => e.relist.as(Json.obj("kept" -> kept.asJson)))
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
      HttpRoutes.of[IO] { case req @ GET -> Root / Lsp =>
        e.needs.languageServer.fold(NotFound())(server =>
          if (asksForSocket(req))
            LspBridge
              .wsResponse(wsb, server, e.needs.workspace, e.needs.loggerFactory)
          else
            // A socket's key with no upgrade is one that a proxy took it from;
            // the page's own question (`lsp.ts`) has neither.
            e.tellBlocked.whenA(req.headers.contains[`Sec-WebSocket-Key`]) *>
              IO.pure(
                Response[IO](Status.UpgradeRequired)
                  .withEntity("This is a WebSocket.")
              )
        )
      } <+> Preview.routes(e.draft, e.pages)
  )

  /** What Ember asks of it as well, which refuses one without a word. */
  private def asksForSocket(req: Request[IO]): Boolean =
    req.headers.contains[Upgrade] &&
      req.headers.get[Connection].exists(_.hasUpgrade)

  private val Blocked =
    "the editor has no Pkl help: a proxy in front of the add-on does not let " +
      "WebSockets through. In Nginx Proxy Manager, turn on Websockets Support " +
      "for this host; the add-on's documentation has it for plain nginx"

  private val Lsp = "lsp"

  /** Again once what is served has moved, which a save or another program's
    * does, and as `deleted` says. Which files are read comes after the files:
    * it waits for a build under way.
    */
  private def listing(
      files: EditorFiles,
      deleted: Stream[IO, Unit],
      site: LiveSite,
      languageServer: Option[String]
  ): Resource[IO, Signal[IO, (Json, Long)]] =
    Stream
      .eval(IO.ref(Option.empty[Set[os.Path]]))
      .flatMap(read =>
        deleted
          .merge(site.moves.debounce(Settled))
          .flatMap(_ =>
            Stream.eval(read.get) ++
              Stream.eval(files.read.map(_.some).flatTap(read.set))
          )
      )
      .evalMap(read => (files.list(read), site.defaultPath, site.paths).tupled)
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
}
