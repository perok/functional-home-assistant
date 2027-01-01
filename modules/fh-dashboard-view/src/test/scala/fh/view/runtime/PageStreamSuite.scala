package fh.view.runtime

import cats.effect.{Deferred, FiberIO, IO, Ref}
import cats.syntax.all.*
import fh.view.runtime.http.{AssetCache, PageShell, PageWire}
import fh.view.runtime.render.{Patch, Renderer, Send}
import fh.view.runtime.session.{Navigation, Session, Tenure}
import fh.view.model.{
  Dashboard,
  LayoutNode,
  PagePath,
  TemplateSlot,
  Theme,
  Value,
  ValueExpr
}
import fh.view.testkit.{FixtureEntity, Slots, TestCard, TestPage}
import org.http4s.{Header, Headers, ServerSentEvent, Status, Uri}

import scala.concurrent.duration.*
import org.http4s.syntax.literals.*

/** A page has one session and one stream, whichever dashboard it shows:
  * [[Server.swap]] is a step that moves both to another, and nothing about the
  * first reaches the page after it.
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

  private def to(slug: String) = Navigation(PagePath(List(slug)))

  private val entities = List(
    FixtureEntity("sensor.a", "a-one"),
    FixtureEntity("sensor.b", "b-one")
  )

  private def server[A](use: TestDashboard => IO[A]): IO[A] =
    TestDashboard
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

  private def navigate(ts: TestDashboard, conn: String, path: String) =
    ts.postResult(
      "sse/navigate",
      body = s"""{"${PageWire.ConnSignal}":"$conn","path":"$path"}"""
    ).map(_._1)

  /** Every event the stream at `doc` sends, collected until the test ends;
    * returned once its opening block is in.
    */
  private def reading(ts: TestDashboard, doc: TestDashboard.Document) =
    reader(ts, doc).map(_._1)

  /** [[reading]], and the fiber reading: cancelled, the page goes away. */
  private def reader(ts: TestDashboard, doc: TestDashboard.Document) =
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

  /** A swap waiting its turn on the session's owner while the stream ends, or
    * asked first with the stream ending behind it: whether it swapped, and the
    * session's tenure once both are done.
    */
  private def swapAndTeardown(
      swapFirst: Boolean
  ): IO[(Boolean, Tenure)] =
    server { ts =>
      for {
        doc <- ts.load()
        read <- reader(ts, doc)
        session <- ts.sessions.get(doc.conn).map(_.get)
        go <- Deferred[IO, Unit]
        busy <- session
          .run(s => go.get.as(Session.Step(s, Send.empty, ())))
          .start
        swap <- queued(ts.server.swap(doc.conn, to("second")))
        end = read._2.cancel *> session.tenure.waitUntil(!held(_))
        moved <-
          if swapFirst then go.complete(()) *> swap.joinWithNever <* end
          else end *> go.complete(()) *> swap.joinWithNever
        _ <- busy.joinWithNever
        tenure <- session.tenure.get
      } yield (moved, tenure)
    }

  /** Started, and given time to reach the owner's queue: it does not say who
    * waits, and 100 ms was too short on a loaded machine.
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
        before <- ts.sessions.get(doc.conn)
        swapped <- ts.server.swap(doc.conn, to("second"))
        _ <- until(seen)(_.exists(mentions("b-one")))
        // Read only by the first dashboard, then only by the second: the
        // second arriving means the first had its chance to be sent.
        _ <- ts.record(FixtureEntity("sensor.a", "a-two"))
        _ <- ts.record(FixtureEntity("sensor.b", "b-two"))
        events <- until(seen)(_.exists(mentions("b-two")))
        after <- ts.sessions.get(doc.conn)
        shown <- after.traverse(_.state.map(_.innermost.slug))
        all <- ts.sessions.all
      } yield {
        assert(swapped)
        assert(!events.exists(mentions("a-two")), clue = events)
        assert(before.exists(b => after.exists(_ eq b)), "the page's session")
        assertEquals(all.keySet, Set(doc.conn))
        assertEquals(shown, Some("second"))
      }
    }
  }

  /** After the landing they would patch the new dashboard's DOM with the old
    * one's bytes.
    */
  test("a step in flight when the page navigates lands before the landing") {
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
                  Send(html = List(Patch.Morph("""<i id="late"></i>"""))),
                  ()
                )
              )
          )
          .start
        _ <- IO.sleep(50.millis)
        _ <- ts.server.swap(doc.conn, to("second"))
        _ <- slow.join
        events <- until(seen)(_.exists(mentions("b-one")))
      } yield {
        val late = events.indexWhere(mentions("late"))
        val moved = events.indexWhere(mentions(s""""${PageWire.PathSignal}""""))
        assert(moved >= 0, clue = events)
        assert(late >= 0 && late < moved, clue = events)
      }
    }
  }

  test("a retry after a swap opens the dashboard the page's path names") {
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        _ <- ts.server.swap(doc.conn, to("second"))
        landed <- retry(ts, doc, "d/second")
        session <- ts.sessions.get(doc.conn).map(_.get)
        tenure <- session.tenure.get
      } yield {
        assertEquals(tenure, Tenure.Lingering(2): Tenure, clue = landed)
        assert(landed.contains("b-one") && !landed.contains("a-one"), landed)
      }
    }
  }

  test("a page whose navigation never landed gets its own dashboard back") {
    // Its session went on to the other one, and the page's URL and DOM did not.
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        _ <- ts.server.swap(doc.conn, to("second"))
        _ <- ts.record(FixtureEntity("sensor.a", "a-two"))
        kept <- retry(ts, doc, "d/first")
        shown <- ts.sessions
          .get(doc.conn)
          .flatMap(_.get.state)
          .map(_.innermost.slug)
      } yield {
        assertEquals(shown, "first")
        assert(kept.contains("a-two") && !kept.contains("b-one"), kept)
      }
    }
  }

  test("a retry refused because its dashboard is gone holds no session") {
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        session <- ts.sessions.get(doc.conn).map(_.get)
        before <- session.tenure.get
        _ <- retryAt(ts, doc, "d/nowhere")
        after <- session.tenure.get
      } yield assertEquals(after, before)
    }
  }

  test("a Back asked on the dashboard the page has left changes nothing") {
    // Its query is that dashboard's: taken for this one's, every variable it
    // does not name would go back to its default.
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        _ <- ts.server.swap(doc.conn, to("second"))
        session <- ts.sessions.get(doc.conn).map(_.get)
        before <- session.state
        answer <- ts.postAnswer(
          "sse/history",
          body = s"""{"${PageWire.ConnSignal}":"${doc.conn}"}""",
          headers = Headers(Header.Raw(PageWire.PathHeader, "d/first"))
        )
        after <- session.state
      } yield {
        assertEquals(answer._1, Status.NoContent)
        assertEquals(after, before)
      }
    }
  }

  /** What the page's stream opens with once it retries, at `path` by then: the
    * URL is the one it was opened with, the signals the page's own.
    */
  private def retry(
      ts: TestDashboard,
      doc: TestDashboard.Document,
      path: String
  ) =
    retryAt(ts, doc, path)
      .flatMap(sseFrom(_)(isCursor))
      .map(_.flatMap(_.data).mkString("\n"))

  private def retryAt(
      ts: TestDashboard,
      doc: TestDashboard.Document,
      path: String
  ) =
    ts.get(
      doc.stream.withQueryParam(
        "datastar",
        s"""{"${PageWire.ConnSignal}":"${doc.conn}","${PageWire.PathSignal}":"$path"}"""
      )
    )

  test("a stream ending after a swap releases the session") {
    swapAndTeardown(swapFirst = true).map { (moved, tenure) =>
      assert(moved, clue = "the swap went first")
      assert(!held(tenure), clue = tenure)
    }
  }

  test("a swap waiting while the stream ends swaps nothing") {
    // Nobody would get the landing, and the page would ask for the target by
    // a load only once it had waited one out.
    swapAndTeardown(swapFirst = false).map { (moved, tenure) =>
      assertEquals(moved, false)
      assert(!held(tenure), clue = tenure)
    }
  }

  test("a swap to a dashboard the server does not serve is refused") {
    server { ts =>
      for {
        doc <- ts.load()
        _ <- reading(ts, doc)
        moved <- ts.server.swap(doc.conn, to("nowhere"))
        kept <- ts.sessions.get(doc.conn).flatMap(_.traverse(_.state))
      } yield {
        assertEquals(moved, false)
        assertEquals(kept.map(_.innermost.slug), Some("first"))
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
          _.exists(mentions(s""""${Dashboard.PathKey.pendingSignal}""""))
        )
      } yield {
        assertEquals(status, Status.NoContent)
        val sent = events.flatMap(_.data).mkString("\n")
        val order = List(
          s""""${PageWire.PathSignal}":"d/second"""",
          s"""<title id="${PageShell.TitleId}">""",
          "b-one",
          s""""${Dashboard.PathKey.pendingSignal}""""
        ).map(sent.indexOf(_))
        assert(order.forall(_ >= 0), clue = (order, sent))
        assertEquals(order, order.sorted, clue = sent)
        assert(!sent.contains("a-one"), sent)
        // One theme, one set of scripts: the head the page has is kept.
        for (kept <- List("fhHead(", "fhScripts(", "<style", "<script"))
          assert(!sent.contains(kept), clue = (kept, sent))
        assert(!sent.contains(s""""${PageWire.ReloadSignal}":true"""), sent)
        // The title and the root land together, under one view transition.
        val landing = events.flatMap(_.data).filter(_.contains("b-one"))
        assertEquals(landing.size, 1, clue = sent)
        for (
          part <- List(
            "mode replace",
            "useViewTransition true",
            s"""<title id="${PageShell.TitleId}">"""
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
        events <- until(seen)(
          _.exists(mentions(s""""${Dashboard.PathKey.pendingSignal}""""))
        )
      } yield {
        // The page knows it can repaint there.
        assert(
          doc.html.contains(PageShell.escapeHtml("\"d/restyled\"")),
          doc.html
        )
        assert(!doc.html.contains("d/themed"), doc.html)
        assertEquals(status, Status.NoContent)
        val sent = events.flatMap(_.data).mkString("\n")
        val head = sent.indexOf(s"""fhHead(["$restyledServed"], [], """)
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
        events <- until(seen)(
          _.exists(mentions(s""""${Dashboard.PathKey.pendingSignal}""""))
        )
        sent = events.flatMap(_.data).mkString("\n")
        file = "assets/(site-[0-9a-f]+[.]js)".r
          .findFirstMatchIn(sent)
          .fold(fail("no script file", clues(sent)))(_.group(1))
        linked <- ts.site.file(file)
      } yield {
        assertEquals(status, Status.NoContent)
        val root = sent.indexOf("mode replace")
        val script = sent.indexOf("fhHead(")
        assert(script >= 0 && script < root, sent)
        assert(linked.exists(_.contains("\"theme:0\"")), clues(file, linked))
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
        kept <- ts.sessions.get(doc.conn).flatMap(_.traverse(_.state))
      } yield {
        List(themed, nowhere, stranger).foreach(
          assertNotEquals(_, Status.NoContent)
        )
        assert(!sent.exists(mentions(s""""${PageWire.PathSignal}"""")), sent)
        assertEquals(kept.map(_.innermost.slug), Some("first"))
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
