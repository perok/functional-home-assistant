package fh.view.runtime.editor

import cats.effect.{IO, Ref, Resource}
import fh.view.fetch.{
  Answer,
  EditorCommand,
  EditorFetch,
  FetchKey,
  SessionProvider
}
import fs2.concurrent.Signal
import io.circe.Json

/** Answers what a page asks about its viewer's unsaved text, of a [[Draft]] of
  * its own. An answer that moves is told of once: whoever still shows it asks
  * again (ADR 0031).
  */
private[runtime] object EditorProvider {

  def open(
      draft: Resource[IO, Draft],
      commands: EditorCommands
  ): SessionProvider.Open[EditorFetch, EditorCommand] =
    rolled =>
      for {
        of <- draft
        build <- of.build
        ofText <- telling(of.numbered, rolled)
        ofBuild <- telling(build, rolled)
      } yield new SessionProvider[EditorFetch, EditorCommand] {
        // Before the answer is read, or a change in between is told to nobody.
        def answer(
            fetch: EditorFetch,
            keys: Iterable[FetchKey]
        ): IO[Answer] = fetch match {
          case EditorFetch.Card(at) => ofText(keys) *> of.card(at)
          case EditorFetch.Build    => ofBuild(keys) *> build.get
        }

        def run(command: EditorCommand, input: Json): IO[Json] =
          commands.run(command, input)
      }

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
