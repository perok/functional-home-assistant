package fh.view.runtime.session

import fh.view.runtime.http.PageWire
import cats.effect.IO
import fh.view.model.{PagePath, SignalId}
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

  /** Ahead of the HTML, so a page that loses any of it asks for the target; its
    * address follows with the receipt (`datastar.ts`).
    */
  def pathSignal: Map[SignalId, Json] =
    Map(PageWire.PathSignal -> Json.fromString(path.url))
}
