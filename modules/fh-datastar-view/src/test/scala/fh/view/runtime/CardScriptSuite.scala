package fh.view.runtime

import cats.effect.IO
import fh.view.build.Minifier
import fh.view.model.CardScript
import fh.view.testkit.{FixtureEntries, PklFixture}
import org.graalvm.polyglot.Context

/** The shell's `fhScripts` running the library's own card scripts, as written
  * and as minified: whatever sets a page is sent, it runs one copy of each, and
  * none of a card it was moved away from.
  */
class CardScriptSuite extends munit.CatsEffectSuite {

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
    IO(scriptsOf(Minifier.piecesOf(wire)))

  private val minified: IO[List[CardScript]] =
    Minifier
      .isolated(os.temp.dir())
      .flatMap(_.dashboard(wire))
      .map(out => scriptsOf(Minifier.piecesOf(out)))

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
      ctx.eval("js", Server.ShellScript)
      ctx.eval("js", "shellLoaded()")
      f(ctx)
    } finally ctx.close()
  }

  private def run(ctx: Context, scripts: List[CardScript]): (Int, Boolean) = {
    ctx.eval("js", Renderer.cardScriptSet(scripts))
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
}
