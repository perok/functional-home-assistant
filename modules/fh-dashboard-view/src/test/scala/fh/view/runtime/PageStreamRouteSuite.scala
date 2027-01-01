package fh.view.runtime

import fh.view.runtime.http.Pages
import fh.view.testkit.TestCard
import fh.view.model.{CardDef, Dashboard, Theme}
import fh.view.testkit.DashboardBuilders.{col, component, lit}

import scala.concurrent.duration.*

/** That the document still streams once it is a RESPONSE.
  *
  * [[SinkStreamingSuite]] proves the walk hands its bytes down incrementally,
  * but it stops at the `Writer`. Everything after that — `readOutputStream`,
  * the entity encoder, the middleware production wraps the route in — could
  * still collect the body and hand it over whole, which would score identically
  * in every benchmark and lose the peak this path exists for.
  */
class PageStreamRouteSuite extends ServerHarness {

  // Several chunks wide, or "it came in one piece" and "it is smaller than one
  // chunk" are the same observation.
  private val Leaves = 400

  private val wideDash = Dashboard(
    cards = Map(
      "leaf" -> TestCard("""<div class="leaf">{{v}}</div>"""),
      "col" -> TestCard(
        """<div>{{{children}}}</div>""",
        regions = Set("children")
      )
    ),
    card = col(
      (1 to Leaves).map(i =>
        component("leaf", "v" -> lit(s"value-$i-" + "x" * 40))
      )*
    ),
    theme = Some(Theme(styles = ".x{color:red}\n" * 200))
  )

  test("a page response is a stream of chunks, not one buffered body") {
    TestDashboard
      .resource(wideDash, Nil)
      .use(
        _.pageResponse().flatMap { res =>
          res.body.chunks
            .map(_.size)
            .compile
            .toList
            .map((res.contentLength, _))
        }
      )
      .timeout(60.seconds)
      .map { (length, chunks) =>
        val total = chunks.sum
        assert(
          total > 4 * Pages.PageChunkBytes,
          s"fixture too small to prove anything: $total bytes"
        )
        // A `Content-Length` means the whole body was known before it was sent,
        // which is exactly what streaming gives up.
        assertEquals(length, None)
        assert(
          chunks.length > 1,
          s"the whole document arrived in ${chunks.length} chunk(s) — " +
            "something downstream of the walk is buffering the page"
        )
        assert(
          chunks.forall(_ <= Pages.PageChunkBytes),
          s"chunk of ${chunks.max} B exceeds ${Pages.PageChunkBytes}"
        )
      }
  }
}
