package fh.view.build

import fh.view.history.HistoryProvider
import fh.view.testkit.{DumpOnTimeout, TestLog}

import cats.effect.{IO, Ref}
import fh.view.model.{Access, Dashboard}
import fh.view.telemetry.Logging
import fh.view.testkit.{FixtureEntries, InlinePieces, PklFixture}
import io.circe.Json
import org.typelevel.log4cats.testing.StructuredTestingLogger

class MinifierSuite extends DumpOnTimeout {

  override val munitIOTimeout = scala.concurrent.duration.Duration(3, "min")

  private val log = Logging.console.getLoggerFromName("MinifierSuite")

  /** The shipped theme, a slider (the one card with a script) and a popup. */
  private lazy val wire: Json = PklFixture
    .eval(
      "minify",
      """amends "@fh-dashboard/entry.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |import "@fh-home/dump.pkl" as dump
        |card = (c.column) {
        |  children {
        |    c.entitySlider(dump.lights.all.first)
        |    c.button("Open", c.view.popup("x", c.title("x")))
        |  }
        |}
        |""".stripMargin
    )
    .value

  private def stored(store: os.Path) =
    Minifier.stored(store, log)

  private val noTool: IO[Minifier.Tool] =
    IO.raiseError(new AssertionError("the minifier was started"))

  private lazy val defaultRoot: Json =
    PklFixture.defaultSite.hcursor
      .downField(Site.IslandsKey)
      .downField(Dashboard.RootSlug)
      .focus
      .getOrElse(fail("the default site has no root"))

  private lazy val siteDefaults =
    Some(
      Site.Defaults(
        PklFixture.defaultSiteTheme,
        Access.default
      )
    )

  private def compiled(json: Json) =
    DashboardBuild.decode(
      json,
      siteDefaults,
      providers = List(HistoryProvider),
      minifier = Minifier.none
    )

  private def minified(m: Minifier, json: Json) =
    DashboardBuild
      .decode(
        json,
        siteDefaults,
        minifier = m,
        providers = List(HistoryProvider)
      )
      .attempt
      .map(_.left.map(_.getMessage))

  private def minifiedOk(m: Minifier, json: Json) =
    minified(m, json).flatMap(
      _.fold(e => IO.raiseError(new AssertionError(e)), IO.pure)
    )

  private def sources(v: Dashboard.Validated) =
    InlinePieces.of(v).map(_._2.source)

  private lazy val brokenWire = wire.hcursor
    .downField("cards")
    .downField("slider")
    .downField("script")
    .withFocus(_ => Json.fromString("function ( {"))
    .top
    .getOrElse(fail("no slider script"))

  test("every inline CSS and JS piece is minified") {
    for {
      in <- compiled(wire)
      out <- stored(os.temp.dir()).flatMap(minifiedOk(_, wire))
    } yield {
      val before = InlinePieces.of(in)
      val after = InlinePieces.of(out).map(_._2).toSet
      assert(before.exists(_._1 == "card 'slider' script"), before.map(_._1))
      // A one-line rule with no comment may already be as small as it gets.
      before
        .filter((_, p) => p.source.contains("\n") || p.source.contains("/*"))
        .foreach { case (where, p) =>
          assert(!after.contains(p), clue = s"$where left as written")
        }
      val css = InlinePieces.of(out).collect {
        case (_, p) if p.lang == Minifier.Lang.Css => p.source
      }
      assert(css.forall(!_.contains("/*")), clue = css)
      val script = InlinePieces.of(out).collectFirst {
        case ("card 'slider' script", p) => p.source
      }
      assert(script.exists(_.contains("pointerdown")), clue = script)
      def bytes(v: Dashboard.Validated) = sources(v).map(_.length).sum
      assert(bytes(out) < bytes(in) * 85 / 100, clue = (bytes(out), bytes(in)))
    }
  }

  test("content the store has seen starts nothing") {
    val store = os.temp.dir()
    for {
      first <- stored(store).flatMap(minifiedOk(_, wire))
      again <- Minifier
        .withTool(store, noTool, log)
        .flatMap(minifiedOk(_, wire))
    } yield assertEquals(sources(again), sources(first))
  }

  test("a batch with nothing new to minify still says so") {
    val store = os.temp.dir()
    val said = StructuredTestingLogger.impl[IO]()
    for {
      _ <- stored(store).flatMap(minifiedOk(_, wire))
      _ <- Minifier.withTool(store, noTool, said).flatMap(minifiedOk(_, wire))
      lines <- said.logged
    } yield assert(
      lines.exists(_.message.contains("already minified (0 failed)")),
      clue = lines
    )
  }

  private def siteOf(theme: Json, islands: (String, Json)*): Json =
    Json.obj(
      "islands" -> Json.fromFields(
        (Dashboard.RootSlug -> defaultRoot.deepMerge(
          Json.obj("theme" -> theme)
        )) :: islands.toList
      ),
      "inside" -> Json.obj(
        Dashboard.RootSlug -> Json.obj(
          "islands" -> Json.fromFields(
            islands.map((name, _) => name -> Json.fromString(name))
          )
        )
      )
    )

  test("a script that does not parse fails the dashboard, naming the card") {
    stored(os.temp.dir()).flatMap(minified(_, brokenWire)).map {
      case Left(e) => assert(e.contains("card 'slider' script"), e)
      case other   => fail(s"expected a failure, got $other")
    }
  }

  test(
    "a site serves minified CSS, and a broken script fails only its dashboard"
  ) {
    // Without a slider: two of one name and another script are refused first.
    val entry = FixtureEntries.progress
    val good = entry.built.value
    val site = siteOf(Json.obj(), "good" -> good, "bad" -> brokenWire)
    stored(os.temp.dir())
      .flatMap(m =>
        Site.decode(
          site,
          minifier = m,
          providers = List(HistoryProvider),
          log = TestLog.log
        )
      )
      .map { decoded =>
        val bySlug = decoded.islands.toMap
        assert(
          bySlug("bad").left.exists(_.contains("card 'slider' script")),
          bySlug("bad")
        )
        val good = bySlug("good").fold(e => fail(e), _.ready)
        assert(!good.css.contains("/*"), good.css.take(200))
        assert(!good.css.contains("\n"), good.css.take(200))
      }
  }

  test(
    "a site is minified in one batch, its theme once for every dashboard"
  ) {
    val site = siteOf(Json.obj(), "a" -> wire, "b" -> wire)
    for {
      starts <- Ref.of[IO, Int](0)
      counted = starts.update(_ + 1) *> IO.blocking(WasmTool())
      m <- Minifier.withTool(os.temp.dir(), counted, log)
      decoded <- Site.decode(
        site,
        minifier = m,
        providers = List(HistoryProvider),
        log = TestLog.log
      )
      started <- starts.get
    } yield {
      assertEquals(started, 1)
      val ds = decoded.islands.map(_._2.fold(e => fail(e), _.ready))
      val (a, b) = (ds(0), ds(1))
      assert(a.theme.styles.nonEmpty && !a.theme.styles.contains("/*"))
      assert(a.theme eq b.theme, "the theme compiled twice")
    }
  }
}
