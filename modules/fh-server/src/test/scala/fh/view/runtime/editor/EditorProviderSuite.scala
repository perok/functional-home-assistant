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
import fh.view.model.PagePath
import fh.view.telemetry.Logging
import fs2.concurrent.SignallingRef
import io.circe.Json
import io.circe.syntax.*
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

    def run(command: EditorCommand, input: (String, Json)*): IO[Json] =
      provider.run(command, Json.obj(input*))

    def isTold: IO[Unit] = told.take.assertEquals(List(key))

    /** Nothing more, whatever the text does. */
    def nothingTold: IO[Unit] =
      IO.sleep(300.millis) *> told.tryTake.assertEquals(None)
  }

  private def asking(f: Asking => IO[Unit]): IO[Unit] =
    workspace.flatMap(asker).use(f)

  private def asker(ws: Workspace): Resource[IO, Asking] =
    for {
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
        ws.dir,
        ws.site,
        false
      )(told.offer)
    } yield Asking(ws, draft, provider, told)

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

  test("what is sent is built, why not is told, and a card has its place") {
    asking { a =>
      /** Why `text` is not built, once that is known. */
      def why(text: String): IO[List[Int]] =
        for {
          wrote <- a.run(
            EditorCommand.Write,
            "files" -> Map("home.pkl" -> text).asJson
          )
          number = wrote.hcursor.get[Long]("number")
          build <- a
            .answer(EditorFetch.Build)
            .flatTap(_ => IO.sleep(20.millis))
            .iterateUntil(_.hcursor.get[Long]("built") == number)
        } yield build.hcursor
          .downField("text")
          .get[List[Json]]("places")
          .getOrElse(Nil)
          .flatMap(_.hcursor.get[Int]("line").toOption)
      def pick(card: Json, built: Long): IO[Json] =
        a.run(
          EditorCommand.Pick,
          "slug" -> "home".asJson,
          "node" -> card.hcursor.get[String]("card").toOption.asJson,
          "built" -> built.asJson
        )
      for {
        _ <- a.draft.show(PagePath(List("home")))
        _ <- assertIO(why(island("x", "c.nope(1)")), List(8))
        _ <- assertIO(why("// above\n" + island("x")), Nil)
        card <- a.run(
          EditorCommand.Find,
          "file" -> "home.pkl".asJson,
          "line" -> 7.asJson,
          "column" -> 3.asJson
        )
        place <- pick(card, 2)
        // Its island did not build with the first, so that is as it was saved.
        before <- pick(card, 1)
        none <- pick(Json.obj("card" -> "nowhere".asJson), 2)
        never <- pick(card, 9)
      } yield {
        assertEquals(place.hcursor.get[String]("file"), Right("home.pkl"))
        assertEquals(place.hcursor.get[Int]("line"), Right(7))
        assertEquals(
          place.hcursor.get[String]("card"),
          card.hcursor.get[String]("card")
        )
        assertEquals(before.hcursor.get[Int]("line"), Right(6))
        assertEquals((none, never), (Json.Null, Json.Null))
      }
    }
  }

  /** The cards offered at once, and whether they still hold. */
  private def cards(a: Asking): IO[(Option[List[String]], Boolean, Long)] =
    a.run(EditorCommand.Cards).map { c =>
      (
        c.hcursor
          .downField("catalogue")
          .get[List[Json]]("cards")
          .toOption
          .map(_.flatMap(_.hcursor.get[String]("name").toOption)),
        c.hcursor.get[Boolean]("holds").getOrElse(false),
        c.hcursor.get[Long]("looks").getOrElse(0L)
      )
    }

  /** Once a look after the `looks`th has ended, why it gave none. */
  private def looked(a: Asking, looks: Long): IO[Option[String]] =
    a.answer(EditorFetch.Build)
      .map(_.hcursor.downField("cards"))
      .flatTap(_ => IO.sleep(20.millis))
      .iterateUntil(_.get[Long]("looks").exists(_ > looks))
      .map(_.get[String]("why").toOption)

  test(
    "what can be added is there at once, saved text's alone the next time"
  ) {
    val mine = """import "@fh-dashboard/components.pkl" as c
                 |word = "helped"
                 |function mine(): c.LayoutNode = c.title("x")
                 |""".stripMargin
    workspace.use { ws =>
      for {
        saved <- asker(ws).use { a =>
          for {
            none <- cards(a)
            _ = assertEquals((none._1, none._2), (None, false))
            _ <- assertIO(looked(a, none._3), None)
            first <- cards(a)
            _ = assert(first._2)
            _ <- a.draft.write(Map("home.pkl" -> island("other")))
            _ <- assertIO(cards(a), first)
            _ <- a.draft.write(Map("helper.pkl" -> mine))
            before <- cards(a)
            _ = assertEquals((before._1, before._2), (first._1, false))
            _ <- assertIO(looked(a, before._3), None)
            now <- cards(a)
            _ = assert(now._1.exists(_.contains("mine")), clue = now)
            _ = assert(now._2)
          } yield first
        }
        next <- asker(ws).use(cards)
      } yield assertEquals((next._1, next._2), (saved._1, true))
    }
  }

  test("a page is told the files there are, and the pages that are served") {
    asking { a =>
      def told = a
        .answer(EditorFetch.Files)
        .map(t =>
          (
            t.hcursor.get[String]("home"),
            t.hcursor.get[List[String]]("pages"),
            t.hcursor
              .get[List[Json]]("files")
              .map(_.flatMap(_.hcursor.get[String]("name").toOption))
          )
        )
      val pages = List("home", "away", "here")
      val files =
        List("away.pkl", "helper.pkl", "home.pkl", "site.pkl", "PklProject")
      for {
        before <- told
        _ <- IO.blocking {
          os.write(a.ws.dir / "new.pkl", "")
          os.write.over(a.ws.dir / "home.pkl", island("saved elsewhere"))
        }
        _ <- a.ws.reload
        _ <- a.isTold
        now <- told
      } yield {
        assertEquals(before._1, Right("home"))
        assertEquals(before._2.map(_.toSet), Right(pages.toSet))
        assertEquals(
          before._3.map(_.toSet -- files),
          Right(Set("components.pkl"))
        )
        assertEquals(now._3.map(_.contains("new.pkl")), Right(true))
      }
    }
  }

  test("a file is read, and saved over the text the editor had") {
    asking { a =>
      def save(text: String, replaces: String) =
        a.run(
          EditorCommand.Save,
          "file" -> "helper.pkl".asJson,
          "text" -> text.asJson,
          "replaces" -> replaces.asJson
        )
      def open(file: String) =
        a.run(EditorCommand.Open, "file" -> file.asJson)
      for {
        was <- open("helper.pkl").map(
          _.hcursor.get[String]("text").toOption.get
        )
        saved <- save("word = \"mine\"\n", was)
        refused <- save("word = \"again\"\n", was)
        now <- open("helper.pkl")
        none <- open("../helper.pkl")
        never <- a
          .run(
            EditorCommand.Save,
            "file" -> "../x.pkl".asJson,
            "text" -> "".asJson,
            "replaces" -> "".asJson
          )
          .attempt
      } yield {
        assertEquals(
          saved,
          Json.obj(
            "written" -> "helper.pkl".asJson,
            "used" -> true.asJson,
            "changed" -> true.asJson
          )
        )
        assertEquals(refused, Json.obj("now" -> "word = \"mine\"\n".asJson))
        assertEquals(now, Json.obj("text" -> "word = \"mine\"\n".asJson))
        assertEquals(none, Json.Null)
        assert(never.isLeft)
      }
    }
  }

  test(
    "an answer that has not moved is told of to nobody, however soon asked"
  ) {
    asking(a =>
      a.card("home.pkl", line, column) *> (1 to 200).toList.traverse_(_ =>
        EditorProvider
          .open(Resource.pure(a.draft), a.ws.dir, a.ws.site, false)(
            a.told.offer
          )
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
