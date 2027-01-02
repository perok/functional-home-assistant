package fh.view.functional

import fh.view.testkit.DumpOnTimeout

import api.homeassistant.ws.domain.HistoryPoint
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.runtime.TestDashboard
import fh.view.testkit.{FakeConfig, HouseFixture}

import scala.concurrent.duration.*

/** A chart on an open page moves when its bucket rolls, with no HA change: its
  * provider logs the fetch's key (ADR 0031).
  */
class ChartTickSuite extends DumpOnTimeout {

  private val sensor = HouseFixture.outsideTemp

  private val entry =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |card = (c.column) {
       |  children {
       |    c.history.chart(dump.entities.${sensor.dumpKey}).window((p) -> p.history.raw(1.h))
       |  }
       |}
       |""".stripMargin

  test("a chart moves when its bucket rolls, with no HA change") {
    // Real time, shifted once the server is up so the hour's one-minute bucket
    // rolls seconds after the page opens.
    for {
      shift <- Ref[IO].of(0L)
      asked <- Ref[IO].of(0)
      clock = (IO.realTimeInstant, shift.get).mapN(_.plusMillis(_))
      result <- TestDashboard
        .fromWorkspace(
          "chart-tick",
          entry,
          List(sensor),
          FakeConfig(recorder =
            Some((from, _, _) =>
              asked
                .update(_ + 1)
                .as(
                  List(
                    HistoryPoint("1", from),
                    HistoryPoint("2", from.plusSeconds(600))
                  )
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
            _ <- client.drain
            before <- asked.get
            _ <- IO.sleep(8.seconds)
            _ <- client.arrived
            sent <- client.drain
            after <- asked.get
          } yield (before, after, sent)
        }
        .timeout(90.seconds)
    } yield {
      val (before, after, sent) = result
      assert(after > before, clue = (before, after))
      assert(
        sent.exists(_.eventType.contains("datastar-patch-elements")),
        clue = sent
      )
    }
  }
}
