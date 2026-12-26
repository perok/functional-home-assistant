package fh.view.runtime.session

import fh.view.runtime.http.{PageShell, PageWire}
import fh.view.runtime.render.{Datastar, PageHead, Renderer, SseFrame}
import cats.data.NonEmptyList
import cats.effect.IO
import fh.view.model.PagePath
import io.circe.Json
import org.http4s.{Request, Uri}

/** Where a navigation takes a page: the path as its URL has it, the query it
  * opens with (Back's; none for a click), and whether the page pushes that URL
  * or Back already moved to it. The step is [[SessionSteps.navigate]].
  */
private[runtime] final case class Navigation(
    path: PagePath,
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
    * of the URL (`datastar.ts`), the target's URL pushed. What the page keeps
    * of itself keeps its params: those starting with one of `kept`.
    */
  def leaveCall(kept: List[String]): String =
    val prefixes = Json.fromValues(kept.map(Json.fromString))
    s"fhLeave(${Json.fromString(path.url).noSpaces}, $push, ${prefixes.noSpaces})"
}

/** A navigation's opening: the head the page has (none when unsure: the whole
  * head is sent), and where the new page can navigate to in turn
  * ([[PageWire.NavSignal]]).
  */
private[runtime] final case class Navigated(
    leaving: Option[PageHead],
    to: Navigation,
    page: PagePath,
    nav: Json
) {

  /** The target's variable shell, whose arrival is the landing (`fhLanded`: the
    * scroll). An element of the landing's own event ([[Patches.landing]]), not
    * a frame after it: it is also what releases the frames the page holds
    * behind the landing (`behind` in `shell.ts`), and the path has to move with
    * the root, since a page that reconnects between the two is given what its
    * path names ([[Server.pathOf]]).
    */
  def landedShell(parts: NonEmptyList[Renderer]): String =
    PageShell.varShell(
      parts.toList.flatMap(_.vars.defaults.keys).toSet,
      init = Some(
        s"$$${PageWire.PathSignal} = ${Json.fromString(to.path.url).noSpaces}; " +
          s"fhLanded(${Json.fromString(page.text).noSpaces})"
      )
    )

  /** The other signals a page load seeds; the ask ended, since the path is
    * committed.
    */
  def landingSignals(parts: NonEmptyList[(Renderer, PagePart)]): SseFrame =
    Datastar.patchSignals(
      Map(
        PageWire.PathAskSignal -> Json.fromString(""),
        PageWire.NavSignal -> nav
      ) ++ parts.toList
        .flatMap((r, s) => PageShell.initialSeeds(r, s.initialValues))
        .map((k, v) => k.initialValueSignal -> Json.fromString(v))
    )
}
