package fh.view.runtime.session

import fh.view.runtime.http.{PageShell, PageWire}
import fh.view.runtime.render.{Datastar, Renderer, SseFrame}
import cats.effect.IO
import io.circe.Json
import org.http4s.{Request, Uri}

/** Where a navigation takes a page: the dashboard, the path it is at, the query
  * it opens with (Back's; none for a click), and whether the page pushes that
  * URL or Back already moved to it. The session swap is [[Server.swap]].
  */
private[runtime] final case class Navigation(
    slug: String,
    path: String,
    query: String = "",
    push: Boolean = true
) {

  /** What [[PageWire.carriedVars]] reads: only the query the target opens at.
    */
  def openingRequest: Request[IO] =
    Request[IO]().withUri(
      Uri().withQueryParam(
        "datastar",
        Json
          .obj(PageWire.QuerySignal.toString -> Json.fromString(query))
          .noSpaces
      )
    )

  /** Run first, on the page it leaves: its scroll saved, its URL mirrors let go
    * of the URL (`datastar.ts`), the target's URL pushed.
    */
  def leaveCall: String =
    s"fhLeave(${Json.fromString(path).noSpaces}, $push)"
}

/** A navigation's opening: the dashboard whose head the page has (none when
  * unsure: the whole head is sent), the new `conn`, and where the new page can
  * navigate to in turn ([[PageWire.NavSignal]]).
  */
private[runtime] final case class Navigated(
    leaving: Option[Renderer],
    to: Navigation,
    conn: String,
    nav: Json
) {

  /** The target's variable shell, whose arrival is the landing (`fhLanded`: the
    * scroll and the tab's `conn`). An element of the landing's own event
    * ([[Patches.landing]]), not a frame after it: it is also what releases the
    * frames the page holds behind the landing (`behind` in `shell.ts`).
    */
  def landedShell(renderer: Renderer): String =
    PageShell.varShell(
      renderer.vars.defaults.keys,
      init = Some(
        s"fhLanded(${Json.fromString(to.slug).noSpaces}, " +
          s"${Json.fromString(conn).noSpaces})"
      )
    )

  /** The signals a page load seeds; the ask ended, since the path is committed.
    */
  def landingSignals(renderer: Renderer, s: SessionState): SseFrame =
    Datastar.patchSignals(
      Map(
        PageWire.PathSignal -> Json.fromString(to.path),
        PageWire.PathAskSignal -> Json.fromString(""),
        PageWire.NavSignal -> nav
      ) ++ PageShell
        .initialSeeds(renderer, s.initialValues)
        .map((k, v) => k.initialValueSignal -> Json.fromString(v))
    )
}
