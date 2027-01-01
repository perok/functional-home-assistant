package fh.view.functional

import fh.view.history.{HistoryFetch}
import fh.view.testkit.DumpOnTimeout

import fh.view.testkit.Sets

import fh.view.testkit.Slots

import fh.view.testkit.TestCard
import api.homeassistant.ws.domain.HistoryPoint
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.history.Windows
import fh.view.model.*
import fh.view.runtime.TestDashboard
import fh.view.testkit.{Conds, FakeConfig, FixtureEntity, HouseFixture}

import scala.concurrent.duration.*

/** A set's clause over a fetch, served: the server answers it before the page
  * decides who is a member.
  */
class DecisionFetchServedSuite extends DumpOnTimeout {

  private val left = HouseFixture.washerRemaining

  // A member while the washer has any history in the last hour.
  private val dashboard = Dashboard(
    cards = Sets.cards ++ Map(
      "item" -> TestCard("<i>{{label}}</i>"),
      "col" -> TestCard(
        "<div>{{{children}}}</div>",
        regions = Set(LayoutNode.DefaultRegion)
      )
    ),
    card = LayoutNode.Component(
      "col",
      slots = Slots.kids(
        Sets.node(
          candidates = List(left.entityId),
          members = Map(
            left.entityId -> Sets.Member(
              List(
                Sets.Clause(
                  Some(
                    ValueExpr(
                      Value.Cel(
                        "size(past) > 0",
                        Map(
                          "past" -> ValueExpr(
                            Value.Fetch(
                              HistoryFetch(
                                left.entityId,
                                Choice.Fixed(Windows.hour)
                              )
                            )
                          )
                        )
                      )
                    )
                  ),
                  LayoutNode.Component(
                    "item",
                    Slots.values(
                      Map("label" -> TemplateSlot(ValueExpr.literal("washing")))
                    )
                  )
                )
              )
            )
          )
        )
      )
    )
  )

  private def page(recorded: Boolean): IO[String] =
    TestDashboard
      .resource(
        dashboard,
        List(left),
        config = FakeConfig(recorder =
          Some((from, _, _) =>
            IO.pure(
              if (recorded) List(HistoryPoint("101", from.plusSeconds(60)))
              else Nil
            )
          )
        )
      )
      .use(_.page())
      .timeout(60.seconds)

  test("a page's set decides its clause by the recorder's answer") {
    for {
      member <- page(recorded = true)
      none <- page(recorded = false)
    } yield {
      assert(member.contains("washing"), clue = member)
      assert(!none.contains("washing"), clue = none)
    }
  }

  private val door = FixtureEntity("binary_sensor.door", "on", Map.empty)

  // The set above, under an If the door opens.
  private val hidable = dashboard.copy(card =
    LayoutNode.Component(
      "col",
      Map(
        LayoutNode.DefaultRegion -> Slots.iff(
          Conds.cmp(
            "state",
            Op.Eq,
            io.circe.Json.fromString("on"),
            Some(door.entityId)
          ),
          dashboard.card
        )
      )
    )
  )

  /** A page open over the roll of the hour's one-minute bucket, seconds after
    * it opens: the recorder has readings until then and none after. `before`
    * runs ahead of the roll, `after` past it.
    */
  private def overARoll[A](before: TestDashboard => IO[Unit])(
      after: (
          TestDashboard,
          TestDashboard.LiveClient,
          Ref[IO, Int],
          Ref[IO, Vector[Int]]
      ) => IO[A]
  ): IO[A] =
    for {
      shift <- Ref[IO].of(0L)
      asked <- Ref[IO].of(0)
      held <- Ref[IO].of(Vector.empty[Int])
      clock = (IO.realTimeInstant, shift.get).mapN(_.plusMillis(_))
      got <- TestDashboard
        .resource(
          hidable,
          List(left, door),
          config = FakeConfig(recorder =
            Some((from, _, _) =>
              asked
                .updateAndGet(_ + 1)
                .map(n =>
                  if (n == 1) List(HistoryPoint("101", from.plusSeconds(60)))
                  else Nil
                )
            )
          ),
          historyClock = clock
        )
        .use { ts =>
          for {
            now <- IO.realTimeInstant
            _ <- shift.set(Math.floorMod(54000L - now.toEpochMilli, 60000L))
            client <- ts.connect()
            _ <- client.arrived
            opened <- client.drain
            _ = assert(opened.toString.contains("washing"), clue = opened)
            kept <- ts.answersHeld
            _ = assertEquals(kept, 1)
            _ <- before(ts)
            _ <- client.drain
            _ <- fs2.Stream
              .eval(ts.answersHeld)
              .append(ts.answersHeldEach)
              .evalMap(n => held.update(_ :+ n))
              .interruptAfter(8.seconds)
              .compile
              .drain
            _ <- client.arrived
            a <- after(ts, client, asked, held)
          } yield a
        }
        .timeout(90.seconds)
    } yield got

  test("a roll asks for what a page shows, and the set moves by its answer") {
    overARoll(_ => IO.unit)((ts, client, asked, held) =>
      for {
        n <- asked.get
        sent <- client.drain
        kept <- held.get
        page <- ts.page()
      } yield {
        assertEquals(n, 2)
        // Replaced in one step: no page is left to ask again.
        assertEquals(kept.distinct, Vector(1))
        assert(
          sent.exists(_.eventType.contains("datastar-patch-elements")),
          clue = sent
        )
        assert(!page.contains("washing"), clue = page)
      }
    )
  }

  test("a roll asks for nothing no page shows; showing it again asks first") {
    overARoll(_.change(door.entityId, "off"))((ts, client, asked, _) =>
      for {
        hidden <- asked.get
        kept <- ts.answersHeld
        _ = assertEquals(kept, 0)
        _ <- ts.change(door.entityId, "on")
        sent <- client.drain
        again <- asked.get
      } yield {
        assertEquals(hidden, 1)
        assertEquals(again, 2)
        assert(!sent.toString.contains("washing"), clue = sent)
      }
    )
  }

  test("an answer that came after its own roll is not kept for good") {
    (
      Ref[IO].of(0L),
      Ref[IO].of(0)
    ).flatMapN { (shift, asked) =>
      // The next roll 6 s away.
      val nearRoll = (IO.realTimeInstant, shift.get).flatMapN((now, s) =>
        shift.set(
          s + Math.floorMod(54000L - now.plusMillis(s).toEpochMilli, 60000L)
        )
      )
      TestDashboard
        .resource(
          dashboard,
          List(left),
          config = FakeConfig(recorder =
            Some((from, _, _) =>
              asked
                .updateAndGet(_ + 1)
                .flatMap(n => IO.whenA(n == 1)(IO.sleep(8.seconds) *> nearRoll))
                .as(List(HistoryPoint("101", from.plusSeconds(60))))
            )
          ),
          historyClock = (IO.realTimeInstant, shift.get).mapN(_.plusMillis(_))
        )
        .use(ts =>
          for {
            _ <- nearRoll
            _ <- ts.page()
            first <- ts.answersHeld
            _ <- ts.forgetConnections
            _ <- IO.sleep(8.seconds)
            later <- ts.answersHeld
          } yield {
            assertEquals(first, 1)
            assertEquals(later, 0)
          }
        )
        .timeout(90.seconds)
    }
  }
}
