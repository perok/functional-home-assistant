package fh.view.runtime

import fh.view.runtime.session.PageWire
import cats.effect.{Deferred, IO, Ref, Resource}
import fh.view.build.Site
import fh.view.testkit.{FixtureEntity, HouseFixture, PklWorkspace, TextSnapshot}
import io.circe.Json
import org.http4s.{ServerSentEvent, Status, Uri}
import org.jsoup.Jsoup

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import org.http4s.syntax.literals.*

/** Every event each operation sends, as a checked-in list: one that is new, or
  * larger, is seen in review. `sbt dashboardSnapshotsUpdate` writes it.
  */
class SentEventsSuite extends ServerHarness {
  import SentEventsSuite.*

  private final case class Tab(
      ts: TestServer,
      conn: String,
      document: TestDashboard.Document,
      seen: Ref[IO, Vector[ServerSentEvent]],
      all: Ref[IO, Vector[ServerSentEvent]]
  ) {

    /** What `act` had sent, whole: a send ends quiet, and nothing follows. */
    def sentBy(act: IO[Any]): IO[Vector[ServerSentEvent]] =
      seen.set(Vector.empty) *> act *> TestDashboard.quiet(
        seen.get.map(_.size)
      ) *>
        seen.get

    /** Presses what reads `label`, on the page or in what it was sent. */
    def press(label: String): IO[Any] =
      all.get.flatMap { sent =>
        val url = (document.html :: sent.toList.flatMap(_.data))
          .flatMap(pressIn(_, label))
          .headOption
          .getOrElse(sys.error(s"nothing to press reads '$label'"))
        ts.postResult(url, body = s"""{"${PageWire.ConnSignal}":"$conn"}""")
      }

    def navigate(path: String, push: Boolean = true): IO[Any] =
      ts.post(
        "sse/navigate",
        body =
          s"""{"${PageWire.ConnSignal}":"$conn","path":"$path","push":$push}"""
      ).map(assertEquals(_, Status.NoContent))

    def stream: IO[Unit] =
      for {
        opened <- Deferred[IO, Unit]
        resp <- ts.get(document.stream)
        _ <- resp.body
          .through(ServerSentEvent.decoder[IO])
          .evalTap(e =>
            seen.update(_ :+ e) *> all.update(_ :+ e) *> IO.whenA(
              e.data.exists(_.contains(PageWire.ReloadHashSignal))
            )(opened.complete(()).void)
          )
          .compile
          .drain
          .start
        _ <- opened.get.timeout(30.seconds)
      } yield ()
  }

  private def tab(ts: TestServer): IO[Tab] =
    for {
      resp <- ts.get(uri"/d/home")
      doc <- resp.bodyText.compile.string.map(TestDashboard.Document.of)
      seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
      all <- Ref[IO].of(Vector.empty[ServerSentEvent])
    } yield Tab(ts, doc.conn, doc, seen, all)

  test("each operation sends what it is recorded to") {
    val workspace = Resource.eval(IO.blocking {
      val ws = os.temp.dir()
      val _ = PklWorkspace.bootstrap(ws, PklWorkspace.dumpOf(entities))
      os.write.over(ws / Site.EntryFile, site("Lamps"))
      ws
    })
    workspace
      .flatMap(ws =>
        TestServer.ofWorkspace(ws, entities).map((ts, _) => (ws, ts))
      )
      .use { (ws, ts) =>
        val out = List.newBuilder[(String, Vector[ServerSentEvent])]
        for {
          t <- tab(ts)
          op = (name: String) =>
            (act: IO[Any]) =>
              t.sentBy(act).map(events => out += name -> events).void
          _ <- op("a page opens its stream")(t.stream)
          _ <- op("a value changes")(ts.record(light("kitchen", 90)))
          _ <- op("a value nothing shows changes")(
            ts.record(light("popped", 90))
          )
          _ <- op("a glyph changes")(
            ts.record(FixtureEntity("sensor.note", "two"))
          )
          _ <- op("a popup opens")(t.press("Open"))
          _ <- op("a popup closes")(t.press("Shut"))
          _ <- op("a tab is chosen")(t.press("Two"))
          _ <- op("the tab before is chosen")(
            t.press("One")
          )
          _ <- op("a member leaves a set")(
            ts.record(light("member", 90, "off"))
          )
          _ <- op("a member comes back")(ts.record(light("member", 50)))
          _ <- op("a member with cards in it leaves")(
            ts.record(light("nested", 90, "off"))
          )
          _ <- op("a member with cards in it comes back")(
            ts.record(light("nested", 50))
          )
          _ <- op("a page is navigated to")(t.navigate("d/away"))
          _ <- op("the page before is navigated to")(t.navigate("d/home"))
          fresh <- tab(ts)
          _ <- fresh.stream
          _ <- ts.forgetConnections *> ts.awaitNoConnections
          _ <- fresh
            .sentBy(fresh.stream)
            .map(e => out += "a forgotten page is back, nothing moved" -> e)
          edited <- tab(ts)
          _ <- edited.stream
          _ <- edited
            .sentBy(
              ts.edit(ws / Site.EntryFile, site("Lights")) *> TestDashboard
                .poll(
                  edited.seen.get
                )(_.exists(_.data.exists(_.contains("Lights"))))
            )
            .map(e => out += "an island is edited" -> e)
        } yield TextSnapshot.check(Golden, written(out.result()))
      }
      .timeout(120.seconds)
  }
}

object SentEventsSuite {

  private val Golden: os.Path =
    TextSnapshot.resources / "goldens" / "sent-events.txt"

  private def light(name: String, brightness: Int, state: String = "on") =
    HouseFixture.kitchenLight.copy(
      entityId = s"light.$name",
      state = state,
      attributes = HouseFixture.kitchenLight.attributes ++ Map(
        "friendly_name" -> Json.fromString(name),
        "brightness" -> Json.fromInt(brightness)
      )
    )

  private val entities =
    FixtureEntity("sensor.note", "one") ::
      List("kitchen", "tabbed", "popped", "member", "nested", "other")
        .map(light(_, 180))

  /** `title` is the home island's own, for an edit of it alone. */
  private def site(title: String) =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |local l = dump.entities
       |card = (c.frame) {
       |  nav = (c.row) { children { c.button("Home", c.view.navigate("home")) c.button("Away", c.view.navigate("away")) } }
       |  main = (c.islands) {
       |    id = "islands"
       |    islands {
       |      ["home"] {
       |        card = (c.column) {
       |          children {
       |            c.title("$title")
       |            c.entitySlider(l.light_kitchen)
       |            (c.tabs) { tabs { ["One"] { c.entitySlider(l.light_tabbed) } ["Two"] { c.title("Second") } } }
       |            c.button("Open", c.view.popup("info", new c.Column { children { c.entitySlider(l.light_popped) c.button("Shut", c.view.closePopup()) } }))
       |            q.from(List(l.light_member)).where(q.eq(q.stateProp, "on")).render((e) -> c.toggle(e)).build()
       |            q.from(List(l.light_nested)).where(q.eq(q.stateProp, "on")).render((e) -> (c.row) { children { c.toggle(e) } }).build()
       |            (c.button("Glyph", c.tap.toggle(l.light_kitchen))) { icon = c.exprOf(l.sensor_note, "value.state == 'one' ? 'mdi:numeric-1' : 'mdi:numeric-2'") }
       |          }
       |        }
       |      }
       |      ["away"] { card = (c.column) { children { c.title("Away") c.entitySlider(l.light_other) } } }
       |    }
       |  }
       |}
       |""".stripMargin

  private val Post = """@post\('([^']+)'""".r

  private def pressIn(markup: String, label: String): Option[String] =
    Jsoup
      .parse(markup)
      .select("[data-on:click]")
      .asScala
      .find(_.text.trim == label)
      .map(_.attr("data-on:click"))
      .flatMap(Post.findFirstMatchIn(_).map(_.group(1)))

  private def written(ops: List[(String, Vector[ServerSentEvent])]): String =
    ops
      .map((name, events) =>
        (s"## $name" ::
          (if (events.isEmpty) List("nothing")
           else events.toList.flatMap(line))).mkString("\n")
      )
      .mkString("", "\n\n", "\n")

  private def line(e: ServerSentEvent): Option[String] = {
    val fields = e.data
      .getOrElse("")
      .linesIterator
      .map(_.span(_ != ' '))
      .toList
      .groupMap(_._1)(_._2.stripPrefix(" "))
    def field(name: String) = fields.get(name).map(_.mkString("\n"))
    e.eventType match
      case Some("datastar-patch-signals") =>
        Some(
          "signals " + io.circe.parser
            .parse(field("signals").getOrElse("{}"))
            .fold(throw _, names)
            .mkString(" ")
        )
      case Some("datastar-patch-elements") =>
        val html = field("elements").getOrElse("")
        Some(
          (List("html", field("mode").getOrElse("outer")) ++
            field("selector") ++ held(html)).mkString(" ")
        )
      case _ => None
  }

  /** What each value is called, not what it is: a hash and a number move with
    * every run.
    */
  private def names(signals: Json): List[String] = {
    def leaves(at: String, j: Json): List[String] = j.asObject match
      case Some(o) if at != PageWire.CursorSignal =>
        o.toList.flatMap((k, v) => leaves(if (at.isEmpty) k else s"$at.$k", v))
      case _ => List(at.replaceAll("""\.t[0-9a-f]{8}$""", ".t#"))
    leaves("", signals).groupBy(identity).toList.sortBy(_._1).map {
      case (n, List(_)) => n
      case (n, several) => s"$n*${several.size}"
    }
  }

  /** The top elements of `html`, and how many nodes and seeded values they
    * hold.
    */
  private def held(html: String): List[String] = {
    val body = Jsoup.parseBodyFragment(html).body
    body.children.asScala.toList.map(e =>
      e.tagName + Option(e.id).filter(_.nonEmpty).fold("")("#" + _) + {
        val nodes = e.select(".fh-cell").size
        if (nodes > 0) s"($nodes nodes)" else ""
      }
    ) ++ {
      val seeds = body.select("[data-signals]").size
      Option.when(seeds > 0)(s"with values in $seeds")
    }
  }
}
