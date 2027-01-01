package fh.view.runtime.editor

import cats.effect.{IO, Ref, Resource}
import fh.view.build.{CardPlaces, PklDraft}
import fh.view.model.NodeId
import fh.view.fetch.{
  Answer,
  EditorCommand,
  EditorFetch,
  FetchKey,
  SessionProvider
}
import fs2.Stream
import fs2.concurrent.Signal
import cats.syntax.all.*
import fh.view.FHError
import fh.view.runtime.session.LiveSite
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2

import scala.concurrent.duration.*

/** Answers what a page asks about its viewer's unsaved text, of a [[Draft]] of
  * its own. An answer that moves is told of once: whoever still shows it asks
  * again (ADR 0031). It serves the preview and the language server beside.
  */
private[runtime] object EditorProvider {

  private val Lsp = "lsp"

  /** `at`: the address of what the instance serves. */
  def open(
      draft: Resource[IO, Draft],
      pagesOf: Draft => Resource[IO, Preview.Pages],
      workspace: os.Path,
      site: LiveSite,
      languageServer: Option[LanguageServer]
  )(at: String): SessionProvider.Open[EditorFetch, EditorCommand] =
    rolled => {
      val files = EditorFiles(workspace)
      val commands = EditorCommands(workspace)
      for {
        of <- draft
        pages <- pagesOf(of)
        build <- of.build
        listed <- listing(
          files,
          site,
          languageServer.as(s"$at/$Lsp")
        )
        ofBuild <- telling(build, rolled)
        ofFiles <- telling(listed, rolled)
      } yield new SessionProvider[EditorFetch, EditorCommand] {
        // Before the answer is read, or a change in between is told to nobody.
        def answer(
            fetch: EditorFetch,
            keys: Iterable[FetchKey]
        ): IO[Answer] = fetch match {
          case EditorFetch.Build =>
            ofBuild(keys) *> build.get.map(b =>
              b.copy(data = b.data.deepMerge(Json.obj("draft" -> at.asJson)))
            )
          case EditorFetch.Files => ofFiles(keys) *> listed.get
        }

        override def serves: WebSocketBuilder2[IO] => HttpRoutes[IO] = wsb =>
          HttpRoutes.of[IO] { case GET -> Root / Lsp =>
            languageServer.fold(NotFound())(
              LspBridge.wsResponse(wsb, _, workspace)
            )
          } <+> Preview.routes(of, pages)

        def run(command: EditorCommand, input: Json): IO[Json] =
          command match {
            case EditorCommand.Open =>
              EditorCommands
                .read[Named](input)
                .flatMap(f => files.text(f.segments))
                .map(_.fold(Json.Null)(t => Json.obj("text" -> t.asJson)))
            case EditorCommand.Save =>
              EditorCommands
                .read[Saving](input)
                .flatMap(s =>
                  files.save(Named(s.file).segments, s.text, s.replaces)
                )
                .flatMap(
                  _.liftTo[IO](
                    FHError(403, "that is no file the editor may write")
                  )
                )
                .map(
                  _.fold(now => Json.obj("now" -> now.asJson), _.asJson)
                )
            case EditorCommand.Cards => of.cards
            case EditorCommand.Write =>
              EditorCommands
                .read[Written](input)
                .flatMap(w => of.write(w.files))
                .map(n => Json.obj("number" -> n.asJson))
            case EditorCommand.Pick =>
              EditorCommands
                .read[Picked](input)
                .flatMap(p =>
                  of.placeOf(p.slug, NodeId.derived(p.node), p.built)
                )
                .map(
                  _.fold(Json.Null)((card, place) =>
                    place.asJson.deepMerge(cardJson(card))
                  )
                )
            case EditorCommand.Find =>
              EditorCommands
                .read[CardPlaces.Item](input)
                .flatMap(of.shown.cardAt)
                .map(_.fold(Json.Null)(cardJson))
            case edit: EditorCommand.OfText => commands.run(edit, input)
          }
      }
    }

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

  /** Takes the keys to tell `rolled` of once `answer` next moves. */
  private def telling[A](
      answer: Signal[IO, A],
      rolled: List[FetchKey] => IO[Unit]
  ): Resource[IO, Iterable[FetchKey] => IO[Unit]] =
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
    } yield keys => asked.update(_ ++ keys)
}
