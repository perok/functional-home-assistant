package fh.view.runtime

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.fetch.{Answer, FetchKey, Provider}
import fh.view.model.Access
import fh.view.runtime.http.{PageWire, Server}
import fh.view.testkit.{DumpOnTimeout, HouseFixture, TestAuth}
import io.circe.Json
import io.circe.syntax.*
import org.http4s.{Method, Request, ServerSentEvent}

import scala.concurrent.duration.*

/** A page asks of its own provider, and has it do things. The provider is one
  * the library does not have, declared here, so this is about who is answered,
  * when, and for how long.
  */
class OwnProviderSuite extends DumpOnTimeout {

  private val entry =
    """amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/core/node.pkl" as nodeMod
      |import "@fh-dashboard/core/simple.pkl" as simpleMod
      |import "@fh-dashboard/core/slot.pkl" as slotMod
      |import "@fh-dashboard/core/tap.pkl" as tapMod
      |
      |access = c.access.public
      |
      |local shown = c.variable("shown")
      |const local answer = slotMod.slot("answer")
      |
      |local class Read extends slotMod.Fetch {
      |  provider = "notes"
      |  name: "read" = "read"
      |}
      |const local move: slotMod.Command = new { provider = "notes"; name = "move" }
      |
      |const local posted: slotMod.PostedJson = new { key = "input"; js = "evt.detail" }
      |const local moves: slotMod.CallSlot = new {
      |  name = "moves"
      |  declares = new slotMod.CommandCall { command = move; input = posted }
      |}
      |
      |local class Peek extends nodeMod.Node {
      |  card = "peek"
      |  cardDef = new nodeMod.CardDef {
      |    template = "<code>\(answer)</code><b data-on:move=\"\(tapMod.post(moves, List(posted)))\"></b>"
      |  }
      |  slots {
      |    answer.of(new slotMod.Reading {
      |      source = new slotMod.FetchRead { fetch = new Read {} }
      |      steps { new simpleMod.JsonStage {}; new simpleMod.JsonTextStep {} }
      |    })
      |    moves
      |  }
      |}
      |
      |card = (c.column) {
      |  vars { shown.defaultingTo("yes") }
      |  children {
      |    c.iff(shown.valueIs("yes")).then(new Peek {})
      |    c.button("Leave", shown.choose("no"))
      |  }
      |}
      |""".stripMargin

  /** The stub: each instance answers with its number, what it is asked and how
    * often its text has moved.
    */
  private final class Drafts(
      opened: Ref[IO, Int],
      val open: Ref[IO, Set[Int]],
      // Moves the text of each instance there is.
      tellings: Ref[IO, Map[Int, IO[Unit]]]
  ) {

    /** One instance: its number, how its text moved, and who asked. */
    final class Draft(
        val n: Int,
        val moves: Ref[IO, Long],
        val asked: Ref[IO, Set[FetchKey]]
    )

    private val notes = new Provider[Unit, Draft] {
      val name = "notes"
      val access: Access = Access.Admin

      def start(needs: Unit, host: Provider.Host) =
        for {
          n <- Resource.make(
            opened.updateAndGet(_ + 1).flatTap(n => open.update(_ + n))
          )(n => open.update(_ - n) *> tellings.update(_ - n))
          moves <- Ref[IO].of(0L).toResource
          asked <- Ref[IO].of(Set.empty[FetchKey]).toResource
          _ <- tellings
            .update(
              _.updated(
                n,
                moves.update(_ + 1) *>
                  asked.get.flatMap(k => host.rolled(k.toList))
              )
            )
            .toResource
        } yield Draft(n, moves, asked)

      override val fetches: List[Provider.Fetch[Draft]] = List(
        Provider.Fetch(
          "read",
          (d, keys) =>
            d.asked.update(_ ++ keys) *> d.moves.get.map(m =>
              Answer(m, Json.fromString(s"draft ${d.n}, text $m"))
            )
        )
      )

      override val commands: List[Provider.Command[Draft]] = List(
        Provider.Command("move")((d: Draft, input: Json) =>
          IO.pure(
            Json.obj(
              "from" -> d.n.asJson,
              "did" -> "move".asJson,
              "with" -> input,
              "none" -> Json.Null
            )
          )
        )
      )
    }

    val placed: Provider.Placed = {
      val ready = notes.on(())
      Provider.Placed(
        ready.declared,
        rolled => ready.open(Provider.Host("", rolled))
      )
    }

    def move(n: Int): IO[Unit] = tellings.get.flatMap(_(n))
  }

  private def served[A](
      linger: FiniteDuration = Server.LingerWindow
  )(f: (TestDashboard, Drafts) => IO[A]): IO[A] =
    (
      Ref[IO].of(0),
      Ref[IO].of(Set.empty[Int]),
      Ref[IO].of(Map.empty[Int, IO[Unit]])
    ).mapN(Drafts(_, _, _))
      .flatMap(drafts =>
        TestDashboard
          .fromWorkspace(
            "d",
            entry,
            List(HouseFixture.kitchenLight),
            windows = Server.SessionWindows.default.copy(linger = linger),
            providers = List(drafts.placed)
          )
          .use(f(_, drafts))
      )
      .timeout(60.seconds)

  private final class Page(
      ts: TestDashboard,
      doc: TestDashboard.Document,
      as: String,
      heard: Ref[IO, String]
  ) {

    private def body(posted: Json) =
      Json
        .obj(
          PageWire.ConnSignal -> Json.fromString(doc.conn),
          "posted" -> posted,
          "seen" -> Json.obj()
        )
        .noSpaces

    /** What its card has the provider do with `input`; what is answered. */
    def move(input: (String, Json)*): IO[String] =
      ts.postResult(
        press("d_c_0_branch_0_0"),
        as = Some(as),
        body = body(Json.obj(input*))
      ).map(_._2)

    def leave: IO[Unit] =
      ts.postResult(press("d_c_1"), as = Some(as), body = body(Json.obj())).void

    private def press(node: String): String =
      TestDashboard
        .pressIn(doc.html, node)
        .getOrElse(sys.error(s"no press on $node: ${doc.html}"))

    /** What its card showed first. */
    val drawn: String =
      "<code>(.*?)</code>".r.findFirstMatchIn(doc.html).fold("")(_.group(1))

    /** Once its stream has said `text`. */
    def hears(text: String): IO[Unit] =
      TestDashboard.poll(heard.get)(_.contains(text)).void

    def allHeard: IO[String] = heard.get
  }

  /** A page of `as` with its stream open. */
  private def page(ts: TestDashboard, as: String): Resource[IO, Page] =
    for {
      doc <- ts.page(as = Some(as)).map(TestDashboard.Document.of).toResource
      heard <- Ref[IO].of("").toResource
      _ <- ts
        .run(Request[IO](Method.GET, doc.stream), as = Some(as))
        .flatMap(
          _.body
            .through(ServerSentEvent.decoder[IO])
            .evalMap(e => heard.update(_ + e.data.getOrElse("")))
            .compile
            .drain
        )
        .background
      _ <- ts.awaitPageStream(doc.conn).toResource
    } yield Page(ts, doc, as, heard)

  test("a page is answered as it is drawn, and again as the answer moves") {
    served() { (ts, drafts) =>
      page(ts, ts.auth.defaultSession).use(p =>
        for {
          _ <- drafts.move(1)
          _ <- p.hears("draft 1, text 1")
          _ <- drafts.move(1)
          _ <- p.hears("draft 1, text 2")
        } yield assertEquals(p.drawn, "&quot;draft 1, text 0&quot;")
      )
    }
  }

  test("a command is done by the page's own provider, for its card alone") {
    val input = Json.obj("text" -> "a".asJson, "line" -> 1.asJson)
    served() { (ts, _) =>
      (
        page(ts, ts.auth.defaultSession),
        page(ts, ts.auth.defaultSession)
      ).tupled
        .use((one, other) =>
          for {
            told <- other.move("input" -> input)
            none <- other.move()
            heard <- one.allHeard
          } yield {
            // Text: a signal's object would lose what is null.
            assertEquals(
              io.circe.parser.parse(told),
              Right(
                Json.obj(
                  "_d_c_0_branch_0_0__output" ->
                    s"""{"from":2,"did":"move","with":${input.noSpaces},"none":null}""".asJson
                )
              )
            )
            assert(none.contains("the press posted no 'input'"), clue = none)
            assert(!heard.contains("did"), clue = heard)
          }
        )
    }
  }

  test("nobody but an admin has a command done") {
    served() { (ts, drafts) =>
      ts.auth
        .sessionFor(TestAuth.guest)
        .flatMap(
          page(ts, _).use(p =>
            for {
              why <- p.move("input" -> Json.obj())
              open <- drafts.open.get
            } yield {
              assert(why.contains("only an admin may do that"), clue = why)
              assertEquals(open, Set.empty)
            }
          )
        )
    }
  }

  test("two pages have a text each, and neither hears of the other's") {
    served() { (ts, drafts) =>
      (
        page(ts, ts.auth.defaultSession),
        page(ts, ts.auth.defaultSession)
      ).tupled
        .use((one, other) =>
          for {
            _ <- drafts.move(1)
            _ <- one.hears("draft 1, text 1")
            // Its own next answer, so what it was sent before is in.
            _ <- drafts.move(2)
            _ <- other.hears("draft 2, text 1")
            heard <- (one.allHeard, other.allHeard).tupled
          } yield {
            assert(!heard._1.contains("draft 2"), clue = heard._1)
            assert(!heard._2.contains("draft 1"), clue = heard._2)
          }
        )
    }
  }

  test("nobody but an admin is answered, whatever the island lets in") {
    served() { (ts, drafts) =>
      ts.auth
        .sessionFor(TestAuth.guest)
        .flatMap(
          page(ts, _).use(p =>
            drafts.open.get.map { open =>
              assertEquals(
                p.drawn,
                "{&quot;error&quot;:&quot;unavailable&quot;}"
              )
              assertEquals(open, Set.empty)
            }
          )
        )
    }
  }

  test("its draft closes once the page shows the card no more") {
    served(linger = 300.millis) { (ts, drafts) =>
      page(ts, ts.auth.defaultSession).use(p =>
        for {
          // Shown and quiet for several limits.
          _ <- IO.sleep(1.second)
          kept <- drafts.open.get
          _ <- p.leave
          _ <- TestDashboard.poll(drafts.open.get)(_.isEmpty)
        } yield assertEquals(kept, Set(1))
      )
    }
  }

  test("its draft closes once the page is gone") {
    served(linger = 300.millis) { (ts, drafts) =>
      page(ts, ts.auth.defaultSession)
        .use(_ => drafts.open.get.assertEquals(Set(1))) *>
        TestDashboard.poll(drafts.open.get)(_.isEmpty).void
    }
  }
}
