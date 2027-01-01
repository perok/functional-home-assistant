package fh.view.runtime.editor

import cats.effect.kernel.Ref
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.{PklBuild, Site, SiteEvalCache}
import fh.view.runtime.TestServer
import fh.view.testkit.{HouseFixture, PklWorkspace, TestAuth}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** What `/edit`'s preview shows of a text that is not saved, and that nobody
  * else is shown any of it.
  */
class DraftSuite extends CatsEffectSuite {

  override val munitIOTimeout: Duration = 2.minutes

  private def island(title: String, more: String = ""): String =
    s"""amends "@fh-dashboard/entry.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |import "helper.pkl"
       |card = c.column(new {
       |  c.title("$title")
       |  c.title(helper.word)
       |  $more
       |})
       |""".stripMargin

  private def site(over: String): String =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |card = (c.frame) {
       |  header = c.title("$over")
       |  main = (c.islands) {
       |    default = "home"
       |    islands {
       |      ["home"] = import("home.pkl")
       |      ["away"] = import("away.pkl")
       |      ["here"] { card = c.title("written here") }
       |    }
       |  }
       |}
       |""".stripMargin

  private val booted: Resource[IO, (os.Path, TestServer)] =
    for {
      ws <- Resource.eval(IO.blocking {
        val dir = os.temp.dir(prefix = "fh-draft-suite")
        val _ = PklWorkspace.bootstrap(
          dir,
          PklWorkspace.dumpOf(HouseFixture.all)
        )
        os.write.over(dir / Site.EntryFile, site("over it"))
        os.write(dir / "helper.pkl", "word = \"helped\"\n")
        os.write(dir / "home.pkl", island("at home"))
        os.write(dir / "away.pkl", island("far away"))
        dir
      })
      booted <- TestServer.ofWorkspace(ws, HouseFixture.all)
    } yield (ws, booted._1)

  /** One editor page, as its script has it. */
  private final class Editor(
      ts: TestServer,
      val id: String,
      told: Ref[IO, Option[Json]]
  ) {
    private def at(path: String) =
      Uri.unsafeFromString(s"/edit/draft/$id$path")

    def write(files: (String, String)*): IO[Unit] =
      ts.run(
        Request[IO](Method.PUT, at("")).withEntity(files.toMap.asJson)
      ).map(r => assertEquals(r.status, Status.NoContent))

    def page(path: String): IO[String] = page(path, ts)

    private def page(path: String, ts: TestServer): IO[String] =
      ts.get(at(s"/d/$path")).flatMap(_.as[String])

    /** The page once it holds `text`. */
    def shows(path: String, text: String): IO[String] =
      eventually(page(path))(_.contains(text), s"'$text' at $path")

    def problem: IO[Option[Json]] = told.get

    def lineOf(html: String, text: String): IO[Json] = {
      val node = """(?s).*<\w+ class="fh-cell[^>]* id="([^"]+)"""".r
      val before = html.take(html.indexOf(text))
      node.findPrefixMatchOf(before) match {
        case Some(m) =>
          val id = m.group(1)
          ts.get(at(s"/edit/node/${id.takeWhile(_ != '_')}/$id/source"))
            .flatMap(_.as[Json])
        case None => IO(fail(s"no cell round '$text'", clues(before)))
      }
    }
  }

  private def eventually[A](ask: IO[A])(
      holds: A => Boolean,
      what: String,
      tries: Int = 400
  ): IO[A] =
    ask.flatMap(a =>
      if (holds(a)) IO.pure(a)
      else if (tries == 0) IO(fail(s"never: $what", clues(a)))
      else IO.sleep(50.millis) *> eventually(ask)(holds, what, tries - 1)
    )

  private def editor(ts: TestServer): Resource[IO, Editor] =
    for {
      id <- Resource.eval(IO.deferred[String])
      told <- Resource.eval(Ref[IO].of(Option.empty[Json]))
      resp <- Resource.eval(ts.get(uri"/edit/draft"))
      _ <- resp.body
        .through(ServerSentEvent.decoder[IO])
        .mapFilter(_.data)
        .evalMap { data =>
          val said = io.circe.parser.parse(data).toOption.get.hcursor
          said
            .get[String]("id")
            .fold(
              _ =>
                told.set(said.downField("problem").focus.filterNot(_.isNull)),
              id.complete(_).void
            )
        }
        .compile
        .drain
        .background
      name <- Resource.eval(id.get)
    } yield Editor(ts, name, told)

  private def editing(f: (os.Path, TestServer, Editor) => IO[Unit]): IO[Unit] =
    booted
      .flatMap((ws, ts) => editor(ts).map((ws, ts, _)))
      .use(f.tupled)

  private def served(ts: TestServer, path: String): IO[String] =
    ts.get(Uri.unsafeFromString(s"/d/$path")).flatMap(_.as[String])

  test("unsaved text shows in the preview of who wrote it, and nowhere else") {
    editing { (ws, ts, mine) =>
      editor(ts).use { theirs =>
        val evaluated = SiteEvalCache.dir(PklBuild.workspaceCacheDir(ws))
        def kept =
          IO.blocking(os.list(evaluated).map(p => (p.last, os.mtime(p))))
        for {
          _ <- mine.shows("home", "at home")
          before <- kept
          _ <- mine.write("home.pkl" -> island("rewritten"))
          html <- mine.shows("home", "rewritten")
          _ = assert(html.contains("over it"), clue = html)
          other <- theirs.page("home")
          _ = assert(!other.contains("rewritten"), clue = other)
          live <- served(ts, "home")
          _ = assert(!live.contains("rewritten"), clue = live)
          _ <- assertIO(
            ts.site.paths.map(_.map(_.text)),
            List("away", "here", "home")
          )
          _ <- assertIO(kept, before)
          _ <- assertIO(mine.problem, None)
          // Undone.
          _ <- mine.write()
          _ <- mine.shows("home", "at home")
        } yield ()
      }
    }
  }

  test("what a page reads is drafted with it, and the site with its own") {
    editing { (_, _, mine) =>
      for {
        _ <- mine.write("helper.pkl" -> "word = \"otherwise\"\n")
        _ <- mine.shows("home", "otherwise")
        _ <- mine.shows("away", "otherwise")
        _ <- mine.write(
          Site.EntryFile -> site("over all").replace("written here", "and here")
        )
        _ <- mine.shows("home", "over all")
        _ <- mine.shows("here", "and here")
        // A file nothing read before.
        _ <- mine.write(
          "home.pkl" -> island("at home").replace("helper", "fresh"),
          "fresh.pkl" -> "word = \"brand new\"\n"
        )
        _ <- mine.shows("home", "brand new")
      } yield ()
    }
  }

  test("text that does not build says where, and the last that did stands") {
    editing { (_, _, mine) =>
      for {
        _ <- mine.write("home.pkl" -> island("rewritten"))
        _ <- mine.shows("home", "rewritten")
        _ <- mine.write("home.pkl" -> island("rewritten", "c.nope(1)"))
        why <- eventually(mine.problem)(_.isDefined, "a problem")
        place = why.get.hcursor.downField("places").downArray
        _ = assertEquals(place.get[String]("file"), Right("home.pkl"))
        _ = assertEquals(place.get[Int]("line"), Right(8))
        _ = assert(!why.get.noSpaces.contains("fh-draft/"), clue = why)
        _ <- mine.page("home").map(h => assert(h.contains("rewritten")))
        // Decoded, and refused by our own checks.
        _ <- mine.write(
          "home.pkl" -> island("x", "c.navButton(\"mdi:home\", \"nowhere\")")
        )
        _ <- eventually(mine.problem)(
          _.exists(_.noSpaces.contains("nowhere")),
          "a link to no page is refused"
        )
        _ <- mine.write("home.pkl" -> island("at last"))
        _ <- mine.shows("home", "at last")
        _ <- eventually(mine.problem)(_.isEmpty, "no problem")
      } yield ()
    }
  }

  test("a card leads to its line in the unsaved text") {
    editing { (_, _, mine) =>
      for {
        _ <- mine.write(
          "home.pkl" -> ("// above\n" + island("rewritten"))
        )
        html <- mine.shows("home", "rewritten")
        place <- mine.lineOf(html, "rewritten")
        _ = assertEquals(place.hcursor.get[String]("file"), Right("home.pkl"))
        _ = assertEquals(place.hcursor.get[Int]("line"), Right(7))
      } yield ()
    }
  }

  // The served site changes for other reasons meanwhile, an earlier save among
  // them.
  test("a saved file is drafted as it is until its reload is done") {
    editing { (ws, ts, mine) =>
      for {
        _ <- mine.shows("home", "at home")
        // No watcher is told.
        _ <- IO.blocking(os.write.over(ws / "home.pkl", island("now on disk")))
        _ <- ts.site.forgetPlaces("away")
        // Longer than a reload settles.
        _ <- IO.sleep(1.second)
        _ <- mine.shows("home", "now on disk")
      } yield ()
    }
  }

  test(
    "saving what is shown, or writing what changes nothing, repaints nothing"
  ) {
    booted.use { (ws, ts) =>
      Resource
        .eval(
          fs2.concurrent.SignallingRef[IO].of(Map.empty[String, Set[String]])
        )
        .flatMap(reads =>
          Draft
            .open(
              ws,
              ts.site,
              ts.server,
              reads,
              fh.view.build.Minifier.none,
              fh.view.telemetry.Logging.console.getLoggerFromName("draft")
            )
            .tupleRight(reads)
        )
        .use { (draft, reads) =>
          val home = fh.view.model.PagePath(List("home"))
          def renderer = draft.shown.rendererFor("home").map(_.get)
          def titled(text: String) =
            eventually(renderer)(
              _.validated.dashboard.toString.contains(text),
              text
            )
          def line = renderer.flatMap { r =>
            val index = r.validated.dashboard.index
            index.all.toList
              .traverse(ix => draft.shown.placeOf("home", index.id(ix)))
              .map(_.flatten.map(_._2.line).minOption)
          }
          for {
            _ <- draft.show(home)
            first <- renderer
            _ <- eventually(line)(_.contains(5), "the served text's line")
            _ <- draft.write(
              Map("home.pkl" -> ("// new\n" + island("at home")))
            )
            _ <- eventually(line)(_.contains(6), "the unsaved text's line")
            _ <- renderer.map(r => assert(r eq first))

            text = island(
              "saved",
              "c.entityCard(dump.entities.sensor_outside_temp)"
            )
            _ <- draft.write(Map("home.pkl" -> text))
            shown <- titled("saved")
            _ <- eventually(reads.get)(
              _.values.exists(_("sensor.outside_temp")),
              "its entity read"
            )
            _ <- ts.edit(ws / "home.pkl", text)
            _ <- eventually(served(ts, "home"))(_.contains("saved"), "live")
            _ <- draft.write(Map.empty)
            // Longer than a reload settles.
            _ <- IO.sleep(1.second)
            _ <- renderer.map(r => assert(r eq shown))
          } yield ()
        }
    }
  }

  test("it is an admin's, and ends with the page that asked for it") {
    booted.use { (_, ts) =>
      for {
        guest <- ts.auth.sessionFor(TestAuth.guest)
        id <- editor(ts).use { mine =>
          val page = Uri.unsafeFromString(s"/edit/draft/${mine.id}/d/home")
          def as(who: Option[String]) =
            ts.run(Request[IO](Method.GET, page), who).map(_.status)
          for {
            _ <- mine.write("home.pkl" -> island("rewritten"))
            _ <- assertIO(ts.get(page).map(_.status), Status.Ok)
            _ <- assertIO(as(None), Status.Unauthorized)
            _ <- assertIO(as(Some(guest)), Status.Forbidden)
            _ <- assertIO(
              ts.run(Request[IO](Method.GET, uri"/edit/draft"), Some(guest))
                .map(_.status),
              Status.Forbidden
            )
          } yield page
        }
        _ <- eventually(ts.get(id).map(_.status))(
          _ == Status.NotFound,
          "the draft gone"
        )
      } yield ()
    }
  }
}
