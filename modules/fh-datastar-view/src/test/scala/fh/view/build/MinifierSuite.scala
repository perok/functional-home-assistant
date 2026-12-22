package fh.view.build

import fh.view.testkit.DumpOnTimeout

import cats.effect.{IO, Ref, Resource}
import fh.view.model.{Access, Dashboard}
import fh.view.runtime.JsIsolate
import fh.view.telemetry.Logging
import fh.view.testkit.{InlinePieces, PklFixture}
import io.circe.Json
import org.graalvm.polyglot.Engine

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

  private def isolated(store: os.Path) =
    Minifier.onEngine(store, JsIsolate.engineOrInHeap(_ => IO.unit), log)

  private val noEngine: Resource[IO, Engine] =
    Resource.raiseError[IO, Engine, Throwable](
      new AssertionError("an engine was started")
    )

  private lazy val siteDefaults =
    Some(Site.Defaults(PklFixture.defaultSiteTheme, Access.default))

  private def compiled(json: Json) =
    DashboardBuild.decode(json, siteDefaults)

  private def minified(m: Minifier, json: Json) =
    DashboardBuild
      .decode(json, siteDefaults, minifier = m)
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
      out <- isolated(os.temp.dir()).flatMap(minifiedOk(_, wire))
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

  test("content the store has seen starts no engine") {
    val store = os.temp.dir()
    for {
      first <- isolated(store).flatMap(minifiedOk(_, wire))
      again <- Minifier
        .onEngine(store, noEngine, log)
        .flatMap(minifiedOk(_, wire))
    } yield assertEquals(sources(again), sources(first))
  }

  test("a script that does not parse fails the dashboard, naming the card") {
    isolated(os.temp.dir()).flatMap(minified(_, brokenWire)).map {
      case Left(e) => assert(e.contains("card 'slider' script"), e)
      case other   => fail(s"expected a failure, got $other")
    }
  }

  test(
    "a site serves minified CSS, and a broken script fails only its dashboard"
  ) {
    val site = Json.obj(
      "theme" -> Json.obj(),
      "dashboards" -> Json.obj("good" -> wire, "bad" -> brokenWire)
    )
    isolated(os.temp.dir())
      .flatMap(m => Site.decode(site, minifier = m))
      .map { decoded =>
        val bySlug = decoded.dashboards.toMap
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
    val siteTheme = PklFixture
      .eval("fixture-site", "amends \"@fh-dashboard/site.pkl\"\n")
      .value
      .hcursor
      .downField("theme")
      .focus
      .getOrElse(fail("the default site sets no theme"))
    val site = Json.obj(
      "theme" -> siteTheme,
      "dashboards" -> Json.obj("a" -> wire, "b" -> wire)
    )
    for {
      engines <- Ref.of[IO, Int](0)
      counted = Resource
        .eval(engines.update(_ + 1))
        .flatMap(_ => JsIsolate.engineOrInHeap(_ => IO.unit))
      m <- Minifier.onEngine(os.temp.dir(), counted, log)
      decoded <- Site.decode(site, minifier = m)
      started <- engines.get
    } yield {
      assertEquals(started, 1)
      val ds = decoded.dashboards.map(_._2.fold(e => fail(e), _.ready))
      val (a, b) = (ds(0), ds(1))
      assert(a.theme.styles.nonEmpty && !a.theme.styles.contains("/*"))
      assert(a.theme eq b.theme, "the theme compiled twice")
    }
  }
}
