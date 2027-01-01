package fh.view.runtime.editor

import cats.effect.{IO, Ref, Resource}
import fh.view.build.CardPlaces
import fs2.Stream
import fh.view.fetch.{Answer, DraftQuestion, FetchKey, SessionProvider}

/** Answers what a page asks about its viewer's unsaved text, of a [[Draft]] of
  * its own. An answer that moves is told of once: whoever still shows it asks
  * again (ADR 0031).
  */
private[runtime] object DraftProvider {

  def open(draft: Resource[IO, Draft]): SessionProvider.Open[DraftQuestion] =
    rolled =>
      for {
        of <- draft
        build <- of.build
        ofText <- telling(of.numbered, rolled)
        ofBuild <- telling(build.discrete, rolled)
      } yield new SessionProvider[DraftQuestion] {
        // Before the answer is read, or a change in between is told to nobody.
        def answer(
            question: DraftQuestion,
            keys: Iterable[FetchKey]
        ): IO[Answer] = question match {
          case DraftQuestion.Card(file, line, column) =>
            ofText(keys) *> of.card(CardPlaces.Item(file, line, column))
          case DraftQuestion.Build => ofBuild(keys) *> build.get
        }
      }

  /** Takes the keys to tell `rolled` of at the next of `moves`. */
  private def telling(
      moves: Stream[IO, Any],
      rolled: List[FetchKey] => IO[Unit]
  ): Resource[IO, Iterable[FetchKey] => IO[Unit]] =
    for {
      asked <- Ref[IO].of(Set.empty[FetchKey]).toResource
      _ <- moves
        .evalMap(_ => asked.getAndSet(Set.empty))
        .filter(_.nonEmpty)
        .evalMap(keys => rolled(keys.toList))
        .compile
        .drain
        .background
    } yield keys => asked.update(_ ++ keys)
}
