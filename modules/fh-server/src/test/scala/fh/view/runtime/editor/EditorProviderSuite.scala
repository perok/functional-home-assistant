package fh.view.runtime.editor

import cats.effect.std.{Queue, Supervisor}
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.Minifier
import fh.view.fetch.{FetchKey, FetchRequest, Instance, Running}
import fh.view.model.PagePath
import fh.view.telemetry.Logging
import fh.view.testkit.LspClient
import fs2.concurrent.SignallingRef
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.implicits.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{HttpRoutes, Request, Status}
import org.typelevel.log4cats.testing.TestingLoggerFactory

import scala.concurrent.duration.*

/** What a page is answered about its viewer's unsaved text, and when it is told
  * to ask again.
  */
class EditorProviderSuite extends CatsEffectSuite {

  override val munitIOTimeout: Duration = 2.minutes

  import DraftFixture.*

  private val at = "provider/one"
  private val noPages = (_: Draft) =>
    Resource.pure[IO, Preview.Pages](
      Preview.Pages(HttpRoutes.empty, IO.pure(Set.empty))
    )
  private val key = FetchKey.Open("editor", Nil)

  private final class Asking(
      val ws: Workspace,
      val draft: Draft,
      provider: Running,
      val told: Queue[IO, List[FetchKey]]
  ) {
    def answer(question: String): IO[Json] =
      provider
        .answer(FetchRequest("editor", question, Json.Null), List(key))
        .map(_.data)

    /** As [[answer]], asked by nobody who would be told of it. */
    def unheard(question: String): IO[Json] =
      provider
        .answer(FetchRequest("editor", question, Json.Null), Nil)
        .map(_.data)

    def run(command: String, input: (String, Json)*): IO[Json] =
      provider.run(command, Json.obj(input*))

    def isTold: IO[Unit] = told.take.assertEquals(List(key))

    /** Nothing more, whatever the text does. */
    def nothingTold: IO[Unit] =
      IO.sleep(300.millis) *> told.tryTake.assertEquals(None)
  }

  private def asking(f: Asking => IO[Unit]): IO[Unit] =
    workspace.flatMap(asker).use(f)

  private def opened(
      ws: Workspace,
      draft: Draft,
      rolled: List[FetchKey] => IO[Unit]
  ): Resource[IO, Running] =
    Supervisor[IO].evalMap(
      Instance.whileShown(
        EditorProvider.instance(
          EditorProvider
            .Needs(
              Resource.pure(draft),
              noPages,
              ws.dir,
              ws.site,
              None,
              Logging.console
            ),
          at
        ),
        rolled,
        _ => IO.pure(true),
        2.minutes,
        _
      )
    )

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
      provider <- opened(ws, draft, told.offer(_))
    } yield Asking(ws, draft, provider, told)

  test("an answer that has moved is told of once, until it is asked again") {
    asking { a =>
      def built(n: Long) = a
        .unheard("build")
        .flatTap(_ => IO.sleep(20.millis))
        .iterateUntil(_.hcursor.get[Long]("built") == Right(n))
      def write(text: String) =
        a.draft.write(Map("home.pkl" -> island(text))).flatMap(built)
      for {
        _ <- a.answer("build")
        _ <- write("rewritten")
        _ <- a.isTold
        _ <- write("once more")
        _ <- a.nothingTold
        _ <- a.answer("build")
        _ <- write("and again")
        _ <- a.isTold
      } yield ()
    }
  }

  test("a page is told which draft it has, and why nothing is built") {
    asking { a =>
      val why = a
        .answer("build")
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
      val id = Some(at)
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
            "write",
            "files" -> Map("home.pkl" -> text).asJson
          )
          number = wrote.hcursor.get[Long]("number")
          build <- a
            .answer("build")
            .flatTap(_ => IO.sleep(20.millis))
            .iterateUntil(_.hcursor.get[Long]("built") == number)
        } yield build.hcursor
          .downField("text")
          .get[List[Json]]("places")
          .getOrElse(Nil)
          .flatMap(_.hcursor.get[Int]("line").toOption)
      def pick(card: Json, built: Long): IO[Json] =
        a.run(
          "pick",
          "slug" -> "home".asJson,
          "node" -> card.hcursor.get[String]("card").toOption.asJson,
          "built" -> built.asJson
        )
      for {
        _ <- a.draft.show(PagePath(List("home")))
        _ <- assertIO(why(island("x", "c.nope(1)")), List(8))
        _ <- assertIO(why("// above\n" + island("x")), Nil)
        card <- a.run(
          "find",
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
    a.run("cards").map { c =>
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
    a.answer("build")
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
        .answer("files")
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

  test("a file is put away, and which the site reads is told") {
    asking { a =>
      def used: IO[Map[String, Option[Boolean]]] =
        a.answer("files")
          .map(
            _.hcursor
              .get[List[Json]]("files")
              .toOption
              .get
              .map(f =>
                f.hcursor.get[String]("name").toOption.get ->
                  f.hcursor.get[Option[Boolean]]("used").toOption.get
              )
              .toMap
          )
      def told(as: Map[String, Option[Boolean]] => Boolean) =
        (used <* IO.sleep(20.millis)).iterateUntil(as)
      def delete(file: String) =
        a.run("delete", "file" -> file.asJson)
      for {
        _ <- IO.blocking(os.write(a.ws.dir / "draft.pkl", "x = 1"))
        _ <- a.ws.reload
        known <- told(_.get("draft.pkl").flatten.isDefined)
        kept <- delete("draft.pkl").map(_.hcursor.get[String]("kept"))
        _ <- told(!_.contains("draft.pkl"))
        text <- IO.blocking(os.read(a.ws.dir / os.SubPath(kept.toOption.get)))
        refused <- List(
          "site.pkl",
          "PklProject",
          "draft.pkl",
          "../beside.pkl",
          "@fh-dashboard/components.pkl"
        ).traverse(delete(_).attempt)
      } yield {
        assertEquals(known("draft.pkl"), Some(false))
        assertEquals(
          List("site.pkl", "home.pkl", "helper.pkl", "PklProject")
            .flatMap(known(_)),
          List(true, true, true, true)
        )
        assertEquals(text, "x = 1")
        assert(refused.forall(_.isLeft), clue = refused)
        assert(os.exists(a.ws.dir / "site.pkl"))
      }
    }
  }

  test("a file is read, and saved over the text the editor had") {
    asking { a =>
      def save(text: String, replaces: String) =
        a.run(
          "save",
          "file" -> "helper.pkl".asJson,
          "text" -> text.asJson,
          "replaces" -> replaces.asJson
        )
      def open(file: String) =
        a.run("open", "file" -> file.asJson)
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
            "save",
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
      (1 to 200).toList.traverse_(_ =>
        opened(a.ws, a.draft, a.told.offer(_))
          .use(p =>
            p.answer(FetchRequest("editor", "build", Json.Null), List(key)) *>
              p.answer(FetchRequest("editor", "files", Json.Null), List(key)) *>
              IO.sleep(2.millis)
          )
      ) *> a.nothingTold
    )
  }

  // What nginx makes of it until it is told to pass an upgrade on.
  test(
    "a socket that lost its upgrade on the way is told of in the log, once"
  ) {
    val logs = TestingLoggerFactory.atomic[IO]()
    val socket = Request[IO](uri = uri"/lsp")
      .putHeaders(
        "Sec-WebSocket-Key" -> "dGhlIHNhbXBsZSBub25jZQ==",
        "Connection" -> "close"
      )
    val warnings = logs.logged.map(_.collect {
      case w: TestingLoggerFactory.Warn => w.message
    })
    workspace
      .flatMap(ws =>
        asker(ws).flatMap(a =>
          EditorProvider.instance(
            EditorProvider.Needs(
              Resource.pure(a.draft),
              noPages,
              ws.dir,
              ws.site,
              Some(LspClient.pkls),
              logs
            ),
            at
          )
        )
      )
      .use { instance =>
        for {
          wsb <- WebSocketBuilder2[IO]
          ask = instance.serves.get(wsb).orNotFound.run(_: Request[IO])
          // The page's own question, which is no lost socket.
          page <- ask(Request[IO](uri = uri"/lsp"))
          quiet <- warnings
          first <- ask(socket)
          _ <- ask(socket)
          said <- warnings
        } yield {
          assertEquals(page.status, Status.UpgradeRequired)
          assertEquals(first.status, Status.UpgradeRequired)
          assertEquals(quiet.size, 0)
          assertEquals(said.size, 1)
          assert(said.head.contains("Websockets Support"), clue = said)
        }
      }
  }

  test(
    "the library and the dump are read as an import names them, and not written"
  ) {
    asking { a =>
      def text(file: String) =
        a.run("open", "file" -> file.asJson)
          .map(_.hcursor.get[String]("text").toOption)
      for {
        facade <- text("@fh-dashboard/components.pkl")
        inside <- text("@fh-dashboard/components/entity.pkl")
        dump <- text("@fh-home/dump.pkl")
        none <- List(
          "@fh-dashboard/../components.pkl",
          "@fh-dashboard",
          "@other/components.pkl"
        ).traverse(text)
        saved <- a
          .run(
            "save",
            "file" -> "@fh-dashboard/components.pkl".asJson,
            "text" -> "mine".asJson,
            "replaces" -> facade.asJson
          )
          .attempt
      } yield {
        assertEquals(
          facade.map(_.linesIterator.toList),
          Some(
            os.read
              .lines(os.resource / "dashboards" / "lib" / "components.pkl")
              .toList
          )
        )
        assert(inside.exists(_.contains("function entityCard(")))
        assert(dump.exists(_.contains("light_kitchen")), clue = dump)
        assertEquals(none.flatten, Nil)
        assert(saved.isLeft)
      }
    }
  }

  test("a file is one the workspace names, and never a path to one") {
    asking(a =>
      a.run(
        "open",
        "file" -> s"../${a.ws.dir.last}/home.pkl".asJson
      ).assertEquals(Json.Null)
    )
  }
}
