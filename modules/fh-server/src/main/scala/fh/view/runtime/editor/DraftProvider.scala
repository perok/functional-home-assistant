package fh.view.runtime.editor

import cats.effect.{IO, Ref, Resource}
import fh.view.build.CardPlaces
import fh.view.fetch.{Answer, DraftQuestion, FetchKey, SessionProvider}

/** Answers what a page asks about its viewer's unsaved text, of a [[Draft]] of
  * its own. Every answer moves with the text, and is told of once: whoever
  * still shows it asks again (ADR 0031).
  */
private[runtime] object DraftProvider {

  def open(draft: Resource[IO, Draft]): SessionProvider.Open[DraftQuestion] =
    rolled =>
      for {
        of <- draft
        asked <- Ref[IO].of(Set.empty[FetchKey]).toResource
        _ <- of.numbered
          .evalMap(_ => asked.getAndSet(Set.empty))
          .filter(_.nonEmpty)
          .evalMap(keys => rolled(keys.toList))
          .compile
          .drain
          .background
      } yield new SessionProvider[DraftQuestion] {
        // Before the text is read, or a change in between is told to nobody.
        def answer(
            question: DraftQuestion,
            keys: Iterable[FetchKey]
        ): IO[Answer] =
          asked.update(_ ++ keys) *> (question match {
            case DraftQuestion.Card(file, line, column) =>
              of.card(CardPlaces.Item(file, line, column))
          })
      }
}
