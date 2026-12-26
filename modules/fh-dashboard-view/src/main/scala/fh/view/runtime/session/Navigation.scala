package fh.view.runtime.session

import fh.view.runtime.http.{PageShell, PageWire}
import fh.view.runtime.render.{Datastar, PageHead, Renderer, SseFrame}
import cats.data.NonEmptyList
import cats.effect.IO
import fh.view.model.Dashboard
import fh.view.runtime.decide.VarKey
import io.circe.Json
import org.http4s.{Request, Uri}

/** Where a navigation takes a page: the dashboard, the path it is at, the query
  * it opens with (Back's; none for a click), and whether the page pushes that
  * URL or Back already moved to it. The step is [[SessionSteps.navigate]].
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
    * of the URL (`datastar.ts`), the target's URL pushed. Where the site's
    * frame stays, its params do too: those that start with the last argument.
    */
  def leaveCall(keepsFrame: Boolean): String =
    val kept =
      if (keepsFrame) VarKey.ParamPrefix + Dashboard.FrameIdPrefix else ""
    s"fhLeave(${Json.fromString(path).noSpaces}, $push, '$kept')"
}

/** A navigation's opening: the head the page has (none when unsure: the whole
  * head is sent), and where the new page can navigate to in turn
  * ([[PageWire.NavSignal]]).
  */
private[runtime] final case class Navigated(
    leaving: Option[PageHead],
    to: Navigation,
    nav: Json
) {

  /** The target's variable shell, whose arrival is the landing (`fhLanded`: the
    * scroll). An element of the landing's own event ([[Patches.landing]]), not
    * a frame after it: it is also what releases the frames the page holds
    * behind the landing (`behind` in `shell.ts`), and the path has to move with
    * the root, since a page that reconnects between the two is given the
    * dashboard its path names ([[Server.slugOf]]).
    */
  def landedShell(page: NonEmptyList[Renderer]): String =
    PageShell.varShell(
      page.toList.flatMap(_.vars.defaults.keys),
      init = Some(
        s"$$${PageWire.PathSignal} = ${Json.fromString(to.path).noSpaces}; " +
          s"fhLanded(${Json.fromString(to.slug).noSpaces})"
      )
    )

  /** The other signals a page load seeds; the ask ended, since the path is
    * committed.
    */
  def landingSignals(page: NonEmptyList[(Renderer, PagePart)]): SseFrame =
    Datastar.patchSignals(
      Map(
        PageWire.PathAskSignal -> Json.fromString(""),
        PageWire.NavSignal -> nav
      ) ++ page.toList
        .flatMap((r, s) => PageShell.initialSeeds(r, s.initialValues))
        .map((k, v) => k.initialValueSignal -> Json.fromString(v))
    )
}
