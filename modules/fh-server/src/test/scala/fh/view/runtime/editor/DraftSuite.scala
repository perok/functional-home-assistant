package fh.view.runtime.editor

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.build.{BuildError, Minifier, PklBuild, Site, SiteEvalCache}
import fh.view.model.PagePath
import fh.view.telemetry.Logging
import fs2.concurrent.SignallingRef
import munit.CatsEffectSuite

import scala.concurrent.duration.*

/** What a draft shows of a text that is not saved, and that the served site and
  * another's draft have none of it.
  */
class DraftSuite extends CatsEffectSuite {

  override val munitIOTimeout: Duration = 2.minutes

  import DraftFixture.*

  private def page(name: String) = PagePath(List(name))

  /** A draft, asked as the editor asks one. */
  private final class Editor(
      val draft: Draft,
      val reads: SignallingRef[IO, Map[String, Set[String]]]
  ) {
    def write(files: (String, String)*): IO[Unit] =
      draft.write(files.toMap).void

    /** What the page's islands are made of. */
    def page(name: String): IO[String] =
      draft.show(DraftSuite.this.page(name)) *> textOf(draft.shown)

    /** Once the page holds `text`. */
    def shows(name: String, text: String): IO[Unit] =
      eventually(page(name))(_.contains(text), s"'$text' at $name").void

    def problem: IO[Option[BuildError]] = draft.problem.head.compile.lastOrError
  }

  private def textOf(site: fh.view.runtime.session.LiveSite): IO[String] =
    site.serving.map(_.values.map(_.dashboard).mkString("\n"))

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

  private def editor(ws: Workspace): Resource[IO, Editor] =
    for {
      reads <- Resource.eval(
        SignallingRef[IO].of(Map.empty[String, Set[String]])
      )
      draft <- Draft.open(
        ws.dir,
        ws.site,
        reads,
        Minifier.none,
        Logging.console.getLoggerFromName("draft")
      )
    } yield Editor(draft, reads)

  private def editing(f: (Workspace, Editor) => IO[Unit]): IO[Unit] =
    workspace.flatMap(ws => editor(ws).tupleLeft(ws)).use(f.tupled)

  test("unsaved text shows in the preview of who wrote it, and nowhere else") {
    editing { (ws, mine) =>
      editor(ws).use { theirs =>
        val evaluated = SiteEvalCache.dir(PklBuild.workspaceCacheDir(ws.dir))
        def kept =
          IO.blocking(os.list(evaluated).map(p => (p.last, os.mtime(p))))
        for {
          _ <- mine.shows("home", "at home")
          before <- kept
          _ <- mine.write("home.pkl" -> island("rewritten"))
          _ <- mine.shows("home", "rewritten")
          _ <- mine.shows("home", "over it")
          other <- theirs.page("home")
          _ = assert(!other.contains("rewritten"), clue = other)
          live <- textOf(ws.site)
          _ = assert(!live.contains("rewritten"), clue = live)
          _ <- assertIO(
            ws.site.paths.map(_.map(_.text)),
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
    editing { (_, mine) =>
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

  // It was the page that was left that came back, and a request for the other
  // waited on an island the draft had dropped.
  test("a page asked for stays, whatever was being built for another") {
    editing { (_, mine) =>
      val away = mine.draft.show(page("away")) *> mine.draft.shown.names
      for {
        _ <- mine.shows("home", "at home")
        _ <- mine.write("helper.pkl" -> "word = \"otherwise\"\n")
        seen <- away.delayBy(5.millis).flatMap { first =>
          mine.draft.shown.names
            .map(_.contains("away"))
            .delayBy(5.millis)
            .replicateA(200)
            .map(first.contains("away") :: _)
        }
      } yield assert(seen.forall(identity), clue = seen)
    }
  }

  test("text that does not build says where, and the last that did stands") {
    editing { (_, mine) =>
      for {
        _ <- mine.write("home.pkl" -> island("rewritten"))
        _ <- mine.shows("home", "rewritten")
        _ <- mine.write("home.pkl" -> island("rewritten", "c.nope(1)"))
        why <- eventually(mine.problem)(_.isDefined, "a problem")
        place = why.get.places.head
        _ = assertEquals((place.file, place.line), ("home.pkl", 8))
        _ = assert(!why.get.toString.contains("fh-draft/"), clue = why)
        _ <- mine.page("home").map(h => assert(h.contains("rewritten")))
        // Decoded, and refused by our own checks.
        _ <- mine.write(
          "home.pkl" -> island("x", "c.navButton(\"mdi:home\", \"nowhere\")")
        )
        _ <- eventually(mine.problem)(
          _.exists(_.message.contains("nowhere")),
          "a link to no page is refused"
        )
        _ <- mine.write("home.pkl" -> island("at last"))
        _ <- mine.shows("home", "at last")
        _ <- eventually(mine.problem)(_.isEmpty, "no problem")
      } yield ()
    }
  }

  test("a card leads to its line in the unsaved text") {
    editing { (_, mine) =>
      for {
        _ <- mine.write(
          "home.pkl" -> ("// above\n" + island("rewritten"))
        )
        _ <- mine.shows("home", "rewritten")
        served <- mine.draft.shown.serving
        index = served("home").dashboard.index
        id = index.all
          .filter(index.node(_).toString.contains("rewritten"))
          .map(index.id)
          .toList
          .last
        place <- mine.draft.shown.placeOf("home", id)
        _ = assertEquals(
          place.map((_, at) => (at.file, at.line)),
          Some(("home.pkl", 7))
        )
      } yield ()
    }
  }

  test(
    "a card is where the text had it that was shown, while another is built"
  ) {
    editing { (_, mine) =>
      import mine.draft
      for {
        told <- IO.ref(0L)
        _ <- draft.show(page("home"))
        index <- draft.shown.serving.map(_("home").dashboard.index)
        id = index.all
          .filter(index.node(_).toString.contains("at home"))
          .map(index.id)
          .toList
          .last
        was <- draft.placeOf("home", id, 0L).map(_.get._2.line)
        write = (above: Int) =>
          draft
            .write(Map("home.pkl" -> ("// new\n" * above + island("at home"))))
            .flatMap(n => eventually(told.get)(_ >= n, s"text $n built"))
        // The next is shown a moment before it is told of: asked without a
        // pause, for many texts.
        asked =
          for {
            n <- told.get
            at <- draft.placeOf("home", id, n)
            now <- told.get
            // None only once three more were built while it was asked.
            _ = if (at.nonEmpty || now < n + 3)
              assertEquals(at.map(_._2.line), Some(was + n.toInt), clue = now)
          } yield ()
        telling = draft.build.use(
          _.discrete
            .evalMap(a =>
              told.set(a.data.hcursor.get[Long]("built").toOption.get)
            )
            .compile
            .drain
        )
        _ <- telling
          .race(asked.foreverM.parReplicateA_(4))
          .race((1 to 30).toList.traverse_(write))
      } yield ()
    }
  }

  // The served site changes for other reasons meanwhile, an earlier save among
  // them.
  test("a saved file is drafted as it is until its reload is done") {
    editing { (ws, mine) =>
      for {
        _ <- mine.shows("home", "at home")
        // No watcher is told.
        _ <- IO.blocking(
          os.write.over(ws.dir / "home.pkl", island("now on disk"))
        )
        _ <- ws.site.forgetPlaces("away")
        // Longer than a reload settles.
        _ <- IO.sleep(1.second)
        _ <- mine.shows("home", "now on disk")
      } yield ()
    }
  }

  test(
    "saving what is shown, or writing what changes nothing, repaints nothing"
  ) {
    editing { (ws, mine) =>
      import mine.{draft, reads}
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
        _ <- draft.show(page("home"))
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
        _ <- IO.blocking(os.write.over(ws.dir / "home.pkl", text))
        _ <- ws.reload
        _ <- textOf(ws.site).map(t => assert(t.contains("saved"), clue = t))
        _ <- draft.write(Map.empty)
        // Longer than a reload settles.
        _ <- IO.sleep(1.second)
        _ <- renderer.map(r => assert(r eq shown))
      } yield ()
    }
  }
}
