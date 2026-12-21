package fh.view.runtime

import cats.effect.IO
import fh.view.model.NodeId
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

  /** What [[Server.carriedVars]] reads: only the query the target opens at. */
  def openingRequest: Request[IO] =
    Request[IO]().withUri(
      Uri().withQueryParam(
        "datastar",
        Json
          .obj(Server.QuerySignal.toString -> Json.fromString(query))
          .noSpaces
      )
    )

  /** Run first, on the page it leaves: its scroll saved, its URL mirrors let go
    * of the URL (`datastar.ts`), the target's URL pushed.
    */
  def leaveCall: String =
    s"fhLeave(${Json.fromString(path).noSpaces}, $push)"
}

/** A navigation's opening: the root it replaces, the dashboard whose head the
  * page has (none when unsure: the whole head is sent), the new `conn`, and
  * where the new page can navigate to in turn ([[Server.NavSignal]]).
  */
private[runtime] final case class Navigated(
    replacing: NodeId,
    leaving: Option[Renderer],
    to: Navigation,
    conn: String,
    nav: Json
) {

  /** After the root: the shell's per-dashboard parts, the signals a page load
    * seeds (the ask ended: the path is committed), and the landing (`fhLanded`:
    * the scroll and the tab's `conn`).
    */
  def landingFrames(renderer: Renderer, s: SessionState): List[SseFrame] =
    List(
      Datastar.patch(
        Server.varShell(renderer.vars.defaults.keys),
        PatchMode.Replace,
        Some(s"#${Server.VarShellId}")
      ),
      Datastar.patchSignals(
        Map(
          Server.PathSignal -> Json.fromString(to.path),
          Server.PathAskSignal -> Json.fromString(""),
          Server.NavSignal -> nav
        ) ++ Server
          .initialSeeds(renderer, s.initialValues)
          .map((k, v) => k.initialValueSignal -> Json.fromString(v))
      ),
      Datastar.script(
        s"fhLanded(${Json.fromString(to.slug).noSpaces}, " +
          s"${Json.fromString(conn).noSpaces})"
      )
    )
}
