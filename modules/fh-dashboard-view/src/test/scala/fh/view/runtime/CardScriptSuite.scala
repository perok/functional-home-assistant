package fh.view.runtime

import fh.view.runtime.http.PageShell
import fh.view.runtime.render.Renderer
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import fh.view.build.{DashboardBuild, Minifier}
import fh.view.model.CardScript
import fh.view.testkit.{FixtureEntries, InlinePieces, PklFixture}
import io.circe.Json
import org.graalvm.polyglot.Context

/** The shell's `fhScripts` running the library's own card scripts, as written
  * and as minified: whatever sets a page is sent, it runs one copy of each, and
  * none of a card it was moved away from.
  */
class CardScriptSuite extends DumpOnTimeout {

  override val munitIOTimeout = scala.concurrent.duration.Duration(3, "min")

  private val entry = FixtureEntries.lightControls

  private lazy val wire =
    PklFixture.eval(entry.slug, entry.source, entry.dump).value

  private def scriptsOf(pieces: List[(String, Minifier.Piece)]) =
    List("colourWheel", "slider").map(card =>
      CardScript(
        card,
        pieces
          .collectFirst {
            case (w, p) if w == s"card '$card' script" => p.source
          }
          .getOrElse(fail(s"no script on card '$card'"))
      )
    )

  private val written: IO[List[CardScript]] =
    DashboardBuild
      .decode(wire, None)
      .map(v => scriptsOf(InlinePieces.of(v)))

  private val minified: IO[List[CardScript]] =
    Minifier
      .stored(os.temp.dir())
      .flatMap(m => DashboardBuild.decode(wire, None, minifier = m))
      .map(out => scriptsOf(InlinePieces.of(out)))

  /** A page with only what the shell and the scripts touch: the scripts'
    * `document` listeners are counted, the shell's own left out, and nothing
    * ever fires.
    */
  private val stubs =
    """globalThis.window = globalThis;
      |globalThis.addEventListener = () => {};
      |globalThis.matchMedia = () => ({ matches: false });
      |const listening = [];
      |const capture = (o) => o === true || !!(o && o.capture);
      |const at = (t, f, o) =>
      |  listening.findIndex(l => l.t === t && l.f === f && l.c === capture(o));
      |globalThis.document = {
      |  addEventListener: (t, f, o) => {
      |    if (at(t, f, o) < 0) listening.push({ t, f, c: capture(o) });
      |  },
      |  removeEventListener: (t, f, o) => {
      |    const i = at(t, f, o);
      |    if (i >= 0) listening.splice(i, 1);
      |  },
      |};
      |let shells = 0;
      |globalThis.shellLoaded = () => { shells = listening.length; };
      |globalThis.listeners = () => listening.length - shells;
      |""".stripMargin

  private def page[A](f: Context => A): A = {
    val ctx = Context.newBuilder("js").build()
    try {
      ctx.eval("js", stubs)
      ctx.eval("js", PageShell.ShellScript)
      ctx.eval("js", "shellLoaded()")
      f(ctx)
    } finally ctx.close()
  }

  private def run(ctx: Context, scripts: List[CardScript]): (Int, Boolean) = {
    ctx.eval("js", Renderer.scriptSet(scripts.map(Renderer.scriptEntry)))
    (
      ctx.eval("js", "listeners()").asInt,
      ctx.eval("js", "typeof window.fhWheel === 'function'").asBoolean
    )
  }

  List("as written" -> written, "minified" -> minified).foreach {
    (form, scripts) =>
      test(s"each card's script runs once, whatever set is sent ($form)") {
        scripts.map { all =>
          val slider = all.filter(_.card == "slider")
          val edited = all.map(c =>
            if (c.card == "slider") c.copy(body = c.body + "\n;") else c
          )
          page { ctx =>
            val opened = run(ctx, all)
            assertEquals(opened, (5, true), clue = "the page load")
            assertEquals(run(ctx, all), opened, clue = "the same set again")
            assertEquals(run(ctx, edited), opened, clue = "an edited slider")
            assertEquals(run(ctx, slider), (5, false), clue = "no wheel card")
            assertEquals(run(ctx, Nil), (0, false), clue = "no card scripts")
            assertEquals(run(ctx, all), opened, clue = "back again")
          }
        }
      }
  }

  test("a theme's inline script returns its undo, through the minifier too") {
    val js =
      """const f = () => {};
        |document.addEventListener('keydown', f);
        |return () => document.removeEventListener('keydown', f);""".stripMargin
    val themed = wire.hcursor
      .downField("theme")
      .withFocus(
        _.mapObject(_.add("inlineScripts", Json.arr(Json.fromString(js))))
      )
      .top
      .getOrElse(fail("no theme on the wire"))
    Minifier
      .stored(os.temp.dir())
      .flatMap(m => DashboardBuild.decode(themed, None, minifier = m))
      .map { out =>
        val body = InlinePieces
          .of(out)
          .collectFirst { case ("theme inlineScripts[0]", p) => p.source }
          .getOrElse(fail("no theme script"))
        val theme = List(CardScript("theme:0", body))
        page { ctx =>
          assertEquals(run(ctx, theme)._1, 1, clue = "the page load")
          assertEquals(run(ctx, theme)._1, 1, clue = "the same set again")
          assertEquals(run(ctx, Nil)._1, 0, clue = "a theme without it")
        }
      }
  }
}
