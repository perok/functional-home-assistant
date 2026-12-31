package fh.view.runtime.editor

import cats.effect.std.Queue
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.{CardEdits, Minifier}
import fh.view.fetch.{
  EditorCommand,
  EditorFetch,
  FetchKey,
  SessionProvider,
  TextPlace
}
import fh.view.telemetry.Logging
import fs2.concurrent.SignallingRef
import io.circe.Json
import munit.CatsEffectSuite

import scala.concurrent.duration.*

/** What a page is answered about its viewer's unsaved text, and when it is told
  * to ask again.
  */
class EditorProviderSuite extends CatsEffectSuite {

  override val munitIOTimeout: Duration = 2.minutes

  import DraftFixture.*

  private val key = FetchKey.Open("draft.card(picked)", Nil)

  private final class Asking(
      val ws: Workspace,
      val draft: Draft,
      provider: SessionProvider[EditorFetch, EditorCommand],
      val told: Queue[IO, List[FetchKey]]
  ) {
    def answer(question: EditorFetch): IO[Json] =
      provider.answer(question, List(key)).map(_.data)

    def card(file: String, line: Int, column: Int): IO[CardEdits.Can] =
      answer(EditorFetch.Card(TextPlace(file, line, column)))
        .flatMap(can => IO.fromEither(can.as[CardEdits.Can]))

    def isTold: IO[Unit] = told.take.assertEquals(List(key))

    /** Nothing more, whatever the text does. */
    def nothingTold: IO[Unit] =
      IO.sleep(300.millis) *> told.tryTake.assertEquals(None)
  }

  private def asking(f: Asking => IO[Unit]): IO[Unit] =
    (for {
      ws <- workspace
      reads <- SignallingRef[IO].of(Map.empty[String, Set[String]]).toResource
      draft <- Draft.open(
        ws.dir,
        ws.site,
        reads,
        Minifier.none,
        Logging.console.getLoggerFromName("draft")
      )
      told <- Queue.unbounded[IO, List[FetchKey]].toResource
      provider <- EditorProvider.open(
        Resource.pure(draft),
        EditorCommands(ws.dir)
      )(
        told.offer
      )
    } yield Asking(ws, draft, provider, told)).use(f)

  // `c.title("at home")`, the first of two in home.pkl.
  private val (line, column) = (6, 3)

  test("a card is answered for as the unsaved text has it") {
    asking(a =>
      for {
        saved <- a.card("home.pkl", line, column)
        _ <- a.draft.write(
          Map(
            "home.pkl" -> island("at home")
              .replace("  c.title(helper.word)\n", "")
          )
        )
        alone <- a.card("home.pkl", line, column)
      } yield {
        assertEquals((saved.why, saved.down.isDefined), (None, true))
        assertEquals(alone.why, Some("It is the only one in its list."))
      }
    )
  }

  test(
    "each answer is told of once its text has moved, by whom it is written"
  ) {
    asking(a =>
      for {
        _ <- a.card("home.pkl", line, column)
        _ <- a.draft.write(Map("home.pkl" -> island("rewritten")))
        _ <- a.isTold
        // Not asked again, so not told again.
        _ <- a.draft.write(Map("home.pkl" -> island("once more")))
        _ <- a.nothingTold
        _ <- a.card("home.pkl", line, column)
        _ <- IO.blocking(
          os.write.over(a.ws.dir / "home.pkl", island("saved elsewhere"))
        )
        _ <- a.ws.reload
        _ <- a.isTold
      } yield ()
    )
  }

  test("a page is told which draft it has, and why nothing is built") {
    asking { a =>
      val why = a
        .answer(EditorFetch.Build)
        .map(_.hcursor)
        .map(c =>
          (
            c.get[String]("draft").toOption,
            c.downField("site").get[String]("message").toOption,
            c.downField("text")
              .downField("places")
              .downArray
              .get[Int]("line")
              .toOption
          )
        )
      val id = Some(a.draft.id)
      for {
        _ <- assertIO(why, (id, None, None))
        _ <- a.draft.write(Map("home.pkl" -> island("x", "c.nope(1)")))
        _ <- a.isTold
        _ <- assertIO(why, (id, None, Some(8)))
        _ <- a.ws.site.hold("boom")
        _ <- a.isTold
        _ <- assertIO(why, (id, Some("boom"), Some(8)))
      } yield ()
    }
  }

  test(
    "an answer that has not moved is told of to nobody, however soon asked"
  ) {
    asking(a =>
      a.card("home.pkl", line, column) *> (1 to 200).toList.traverse_(_ =>
        EditorProvider
          .open(Resource.pure(a.draft), EditorCommands(os.pwd))(a.told.offer)
          .use(p =>
            p.answer(EditorFetch.Build, List(key)) *>
              p.answer(
                EditorFetch.Card(TextPlace("home.pkl", line, column)),
                List(key)
              )
              *> IO.sleep(2.millis)
          )
      ) *> a.nothingTold
    )
  }

  test("a file is one the workspace names, and never a path to one") {
    asking { a =>
      val around = s"../${a.ws.dir.last}/home.pkl"
      a.card(around, line, column)
        .map(can => assertEquals(can.why, Some(s"There is no $around.")))
    }
  }
}
