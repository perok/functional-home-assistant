package fh.view.runtime

import cats.effect.{Deferred, FiberIO, IO, Ref}
import cats.syntax.all.*
import fh.view.runtime.http.{AssetCache, PageShell, PageWire}
import fh.view.runtime.render.{Datastar, Renderer}
import fh.view.runtime.session.{Navigation, Session, Tenure}
import fh.view.model.{
  Dashboard,
  LayoutNode,
  TemplateSlot,
  Theme,
  Value,
  ValueExpr
}
import fh.view.testkit.{FixtureEntity, Slots, TestCard, TestPage}
import org.http4s.{ServerSentEvent, Status, Uri}

import scala.concurrent.duration.*
import org.http4s.syntax.literals.*

/** A page's stream serves one session at a time: [[Server.swap]] swaps it from
  * one dashboard's session to another's, and nothing about the first reaches
  * the page after that.
  */
class PageStreamSuite extends ServerHarness {

  private def leaf(slug: String, entity: String): Dashboard = TestPage.around(
    Dashboard(
      cards = Map(
        "col" -> TestCard(
          "<div>{{{children}}}</div>",
          regions = Set("children")
        ),
        "card" -> TestCard("<span>{{state}}</span>")
      ),
      card = LayoutNode.Component(
        "col",
        slots = Slots.kids(
          LayoutNode.Component(
            "card",
            slots = Slots.values(
              Map(
                "state" -> TemplateSlot(ValueExpr(Value.Entity(Some(entity))))
              )
            )
          )
        )
      ),
      slug = slug
    )
  )

  private val RestyledSheet = "https://example.test/restyled.css"

  // What the page is given: the asset cache's local copy.
  private val restyledServed = s"assets/${AssetCache.hashName(RestyledSheet)}"

  private def to(slug: String) = Navigation(slug, s"d/$slug")

  private val entities = List(
    FixtureEntity("sensor.a", "a-one"),
    FixtureEntity("sensor.b", "b-one")
  )

  private def server[A](use: TestServer => IO[A]): IO[A] =
    TestServer
      .resource(
        leaf("first", "sensor.a"),
        entities,
        others = List(
          leaf("second", "sensor.b"),
          // A theme script: a head no patch can turn into this one.
          leaf("themed", "sensor.b").copy(theme =
            Some(Theme(scripts = List("https://example.test/theme.js")))
          ),
          // Inline scripts and banners only: both swapped in place.
          leaf("scripted", "sensor.b").copy(theme =
            Some(
              Theme(
                inlineScripts = List("void 0;"),
                offlineBanners = "<p>Lost</p>"
              )
            )
          ),
          // Other stylesheets only: `fhHead` swaps them.
          leaf("restyled", "sensor.b")
            .copy(theme = Some(Theme(stylesheets = List(RestyledSheet))))
        )
      )
      .use(use)
      .timeout(60.seconds)

  private def navigate(ts: TestServer, conn: String, path: String) =
    ts.postResult(
      "sse/navigate",
      body = s"""{"${PageWire.ConnSignal}":"$conn","path":"$path"}"""
    ).map(_._1)

  /** Every event the stream at `doc` sends, collected until the test ends;
    * returned once its opening block is in.
    */
  private def reading(ts: TestServer, doc: TestServer.Document) =
    reader(ts, doc).map(_._1)

  /** [[reading]], and the fiber reading: cancelled, the page goes away. */
  private def reader(ts: TestServer, doc: TestServer.Document) =
    for {
      seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
      opened <- Deferred[IO, Unit]
      resp <- ts.get(doc.stream)
      fiber <- resp.body
        .through(ServerSentEvent.decoder[IO])
        .evalTap(e =>
          seen.update(_ :+ e) *>
            IO.whenA(isCursor(e))(opened.complete(()).void)
        )
        .compile
        .drain
        .start
      _ <- opened.get.timeout(60.seconds)
    } yield (seen, fiber)

  /** A swap and the stream's teardown, queued on the swap lock in that order,
    * or the other: what the swap returned, and the tenures of the session left
    * and the one swapped to.
    */
  private def swapAndTeardown(
      swapFirst: Boolean
  ): IO[(Option[String], List[Tenure])] =
    server { ts =>
      for {
        doc <- ts.load()
        read <- reader(ts, doc)
        pageStream <- ts.sessions.streamOf(doc.conn).map(_.get)
        old <- ts.sessions.get(doc.conn).map(_.get)
        swap = ts.server.swap(doc.conn, to("second"))
        fibers <- pageStream.swapping.lock.surround(
          if swapFirst then (queued(swap), queued(read._2.cancel)).tupled
          else queued(read._2.cancel).flatMap(t => queued(swap).map((_, t)))
        )
        moved <- fibers._1.joinWithNever
        _ <- fibers._2.joinWithNever
        next <- moved.flatTraverse(ts.sessions.get)
        tenures <- (old :: next.toList).traverse(_.tenure.get)
      } yield (moved, tenures)
    }

  /** Started, and given time to reach the lock it queues on: a `Mutex` does not
    * say who waits, and 100 ms was too short on a loaded machine.
    */
  private def queued[A](io: IO[A]): IO[FiberIO[A]] =
    io.start <* IO.sleep(500.millis)

  private def held(t: Tenure) = t match
    case Tenure.Held(_) => true
    case _              => false

  private def until(seen: Ref[IO, Vector[ServerSentEvent]])(
      p: Vector[ServerSentEvent] => Boolean
  ): IO[Vector[ServerSentEvent]] =
    (IO.sleep(10.millis) *> seen.get).iterateUntil(p).timeout(60.seconds)

  private def mentions(text: String)(e: ServerSentEvent): Boolean =
    e.data.exists(_.contains(text))

  test(
    "a swapped stream serves the new dashboard, and nothing of the old one"
  ) {
    server { ts =>
      for {
        doc <- ts.load()
        seen <- reading(ts, doc)
        next <- ts.server.swap(doc.conn, to("second")).map(_.get)
        _ <- until(seen)(_.exists(mentions("b-one")))
        // Read only by the first dashboard, then only by the second: the
        // second arriving means the first had its chance to be sent.
        _ <- ts.record(FixtureEntity("sensor.a", "a-two"))
        _ <- ts.record(FixtureEntity("sensor.b", "b-two"))
        events <- until(seen)(_.exists(mentions("b-two")))
        old <- ts.sessions.get(doc.conn)
        moved <- ts.sessions.get(next)
      } yield {
        assert(!events.exists(mentions("a-two")), clue = events)
        assert(events.exists(mentions(next)), clue = "the new conn is sent")
        assertEquals(old, None, clue = "the session it left is dropped")
        assertEquals(moved.map(_.slug), Some("second"))
      }
    }
  }

  /** A step of the old session still running when the swap starts is waited
    * for, so its frames land before the new session's: after them, they would
    * patch the new dashboard's DOM with the old one's bytes. Not waited for, it
    * usually dies with the retired session, which hides the window where it
    * does not; so this asserts the wait.
    */
  test("an old session's step in flight lands before the new session's") {
    server { ts =>
      for {
        doc <- ts.load()
        seen <- reading(ts, doc)
        old <- ts.sessions.get(doc.conn).map(_.get)
        slow <- old
          .run(s =>
            IO.sleep(300.millis)
              .as(
                Session.Step(
                  s,
                  List(Datastar.patchElements(List("""<i id="late"></i>"""))),
                  ()
                )
              )
          )
          .start
        _ <- IO.sleep(50.millis)
        next <- ts.server.swap(doc.conn, to("second")).map(_.get)
        _ <- slow.join
        events <- until(seen)(_.exists(mentions("b-one")))
      } yield {
        val late = events.indexWhere(mentions("late"))
        val moved = events.indexWhere(mentions(next))
        assert(moved >= 0, clue = events)
        assert(late >= 0 && late < moved, clue = events)
      }
    }
  }

  test("a retry after a swap adopts the new session, at the URL it opened") {
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        next <- ts.server.swap(doc.conn, to("second")).map(_.get)
        // A retry repeats the stream's URL; only its `conn` moved.
        retried <- ts.get(
          doc.stream.withQueryParam(PageWire.ConnSignal: String, next)
        )
        opening <- sseFrom(retried)(isCursor)
        session <- ts.sessions.get(next)
        tenure <- session.traverse(_.tenure.get)
        first <- ts.sessions.get(doc.conn)
      } yield {
        assertEquals(tenure, Some(Tenure.Lingering(2): Tenure), clue = opening)
        assertEquals(first, None, clue = "the old conn is not minted again")
      }
    }
  }

  test("a stream ending during a swap releases the session swapped to") {
    // Its teardown read `serving` unlocked, mid-swap: it released the session
    // left, and the one swapped to stayed held by a stream that was gone.
    swapAndTeardown(swapFirst = true).map { (moved, tenures) =>
      assert(moved.isDefined, clue = "the swap went first")
      assert(!tenures.exists(held), clue = tenures)
    }
  }

  test("a swap waiting while the stream ends swaps nothing") {
    // It held the stream from before the lock, and swapped a new session
    // onto it after the teardown had released the old one.
    swapAndTeardown(swapFirst = false).map { (moved, tenures) =>
      assertEquals(moved, None)
      assert(!tenures.exists(held), clue = tenures)
    }
  }

  test("a swap to a dashboard the server does not serve is refused") {
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        moved <- ts.server.swap(doc.conn, to("nowhere"))
        kept <- ts.sessions.get(doc.conn)
      } yield {
        assertEquals(moved, None)
        assertEquals(kept.map(_.slug), Some("first"))
      }
    }
  }

  test("a navigation repaints the page in place, as a load of the target") {
    server { ts =>
      for {
        doc <- ts.load()
        seen <- reading(ts, doc)
        _ <- seen.set(Vector.empty)
        status <- navigate(ts, doc.conn, "d/second")
        events <- until(seen)(
          _.exists(mentions(s""""${PageWire.PathSignal}":"d/second""""))
        )
      } yield {
        assertEquals(status, Status.NoContent)
        val sent = events.flatMap(_.data).mkString("\n")
        val order = List(
          "fhLeave(\"d/second\", true)",
          s"""<title id="${PageShell.TitleId}">""",
          s"""id="${PageShell.VarShellId}"""",
          PageShell.escapeHtml("fhLanded(\"second\","),
          "b-one",
          s""""${PageWire.PathSignal}":"d/second""""
        ).map(sent.indexOf(_))
        assert(order.forall(_ >= 0), clue = (order, sent))
        assertEquals(order, order.sorted, clue = sent)
        assert(!sent.contains("a-one"), sent)
        // One theme, one set of scripts: the head the page has is kept.
        for (kept <- List("fhHead(", "fhScripts(", "<style"))
          assert(!sent.contains(kept), clue = (kept, sent))
        assert(!sent.contains(s""""${PageWire.ReloadSignal}":true"""), sent)
        // The title, the root and `fhLanded` land together, under one view
        // transition: Datastar runs a later event without waiting for it.
        val landing = events.flatMap(_.data).filter(_.contains("b-one"))
        assertEquals(landing.size, 1, clue = sent)
        for (
          part <- List(
            "mode replace",
            "useViewTransition true",
            s"""<title id="${PageShell.TitleId}">""",
            "fhLanded("
          )
        )
          assert(landing.head.contains(part), clue = (part, landing))
        assertEquals(sent.split("useViewTransition").length, 2, clue = sent)
      }
    }
  }

  test("a target with other stylesheets repaints, its sheets swapped first") {
    server { ts =>
      for {
        doc <- ts.load()
        seen <- reading(ts, doc)
        _ <- seen.set(Vector.empty)
        status <- navigate(ts, doc.conn, "d/restyled")
        events <- until(seen)(_.exists(mentions("fhLanded(")))
      } yield {
        // The page knows it can repaint there.
        assert(
          doc.html.contains(PageShell.escapeHtml("\"d/restyled\"")),
          doc.html
        )
        assert(!doc.html.contains("d/themed"), doc.html)
        assertEquals(status, Status.NoContent)
        val sent = events.flatMap(_.data).mkString("\n")
        val head = sent.indexOf(s"""fhHead(["$restyledServed"], [], [])""")
        assert(head >= 0 && head < sent.indexOf("mode replace"), sent)
      }
    }
  }

  test("a target whose theme differs by inline scripts and banners repaints") {
    server { ts =>
      for {
        doc <- ts.load()
        seen <- reading(ts, doc)
        _ <- seen.set(Vector.empty)
        status <- navigate(ts, doc.conn, "d/scripted")
        events <- until(seen)(_.exists(mentions("fhLanded(")))
      } yield {
        assertEquals(status, Status.NoContent)
        val sent = events.flatMap(_.data).mkString("\n")
        val root = sent.indexOf("mode replace")
        val script = sent.indexOf("\"theme:0\"")
        assert(script >= 0 && script < root, sent)
        // In the root's own event, so they swap in the same morph.
        val landing =
          events.flatMap(_.data).filter(_.contains("useViewTransition"))
        assertEquals(landing.size, 1, clue = sent)
        assert(
          landing.head.contains(
            s"""<div id="${Renderer.BannersId}" style="display:contents"><p>Lost</p></div>"""
          ),
          clue = landing
        )
      }
    }
  }

  test("a target with another head is refused, and the page keeps its stream") {
    server { ts =>
      for {
        doc <- ts.load()
        seen <- reading(ts, doc)
        _ <- seen.set(Vector.empty)
        themed <- navigate(ts, doc.conn, "d/themed")
        nowhere <- navigate(ts, doc.conn, "d/nowhere")
        stranger <- navigate(ts, "no-such-conn", "d/second")
        _ <- IO.sleep(200.millis)
        sent <- seen.get
        kept <- ts.sessions.get(doc.conn)
      } yield {
        List(themed, nowhere, stranger).foreach(
          assertNotEquals(_, Status.NoContent)
        )
        assert(!sent.exists(mentions("fhLeave(")), sent)
        assertEquals(kept.map(_.slug), Some("first"))
      }
    }
  }

  test(
    "the page's path opens its dashboard when the server forgot the session"
  ) {
    server { ts =>
      val signals =
        s"""{"${PageWire.ConnSignal}":"forgotten","${PageWire.PathSignal}":"d/second"}"""
      for {
        resp <- ts.get(
          uri"/sse/dashboard/first/patch"
            .withQueryParam("datastar", signals)
        )
        opening <- sseFrom(resp)(isCursor)
      } yield {
        val sent = opening.flatMap(_.data).mkString("\n")
        assert(sent.contains("b-one") && !sent.contains("a-one"), sent)
      }
    }
  }
}
