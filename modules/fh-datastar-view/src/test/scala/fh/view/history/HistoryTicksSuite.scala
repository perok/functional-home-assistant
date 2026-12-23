package fh.view.history

import fh.view.testkit.DumpOnTimeout

import api.homeassistant.ws.domain.StatisticsPeriod
import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.fetch.{FetchIdentity, FetchKey}
import fh.view.model.NodeId
import io.github.iltotore.iron.*

import java.time.Instant
import java.util.Base64
import scala.concurrent.duration.*

/** A request starts its key's ticks; a tick logs the key and forgets its
  * requests, so only what is asked again keeps ticking (ADR 0031). On the fake
  * clock, which starts at the epoch.
  */
class HistoryTicksSuite extends DumpOnTimeout {

  private val hour: Window = Window.Raw(3600L) // a 1-minute bucket
  private val week: Window = Window.Raw(604800L) // a 14-minute bucket

  private object NoRows extends SeriesSource {
    def raw(start: Instant, end: Instant, entityId: String) = IO.pure(Nil)
    def statistics(
        start: Instant,
        end: Instant,
        entityId: String,
        period: StatisticsPeriod
    ) = IO.pure(Nil)
  }

  private def key(name: String) =
    FetchKey.Open(
      name,
      List(FetchKey.Declared("d", NodeId.derived("panel"), "window"))
    )

  private def ask(h: History, k: FetchKey, w: Window) =
    h.answer(FetchIdentity.Instance, "sensor.t", w, List(k)).void

  /** Runs `body` with the ticks on, and the seconds each tick came at with what
    * it logged. `reask` is what the readers a tick dirtied ask again.
    */
  private def ticking(
      reask: (History, List[FetchKey]) => IO[Unit] = (_, _) => IO.unit,
      seed: Option[String] = None
  )(body: History => IO[Unit]): IO[List[(Long, Set[FetchKey])]] =
    TestControl.executeEmbed(
      for {
        h <- History.create(NoRows)
        log <- Ref[IO].of(List.empty[(Long, Set[FetchKey])])
        ticks <- h
          .ticks(keys =>
            IO.realTime.flatMap(t =>
              log.update(_ :+ (t.toSeconds -> keys.toSet))
            ) *> reask(h, keys)
          )
          .start
        _ <- body(h)
        _ <- ticks.cancel
        logged <- log.get
      } yield logged,
      seed = seed
    )

  test("nothing is ticked before a request") {
    ticking()(_ => IO.sleep(1.hour)).map(assertEquals(_, Nil))
  }

  test("a key nobody asks for again stops after its one tick") {
    ticking()(h => ask(h, key("a"), hour) *> IO.sleep(1.hour))
      .map(assertEquals(_, List(60L -> Set(key("a")))))
  }

  test("a key asked again ticks at every roll of its bucket") {
    ticking((h, keys) => keys.traverse_(ask(h, _, hour)))(h =>
      ask(h, key("a"), hour) *> IO.sleep(200.seconds)
    ).map(ticks => assertEquals(ticks.map(_._1), List(60L, 120L, 180L)))
  }

  test("keys due at one instant are logged together") {
    // Over many schedules: one in seventy also ticked with nothing due.
    (1 to 500).toList.traverse_ { n =>
      val seed = Base64.getEncoder.encodeToString(n.toString.getBytes)
      ticking(seed = Some(seed))(h =>
        ask(h, key("a"), hour) *> ask(h, key("b"), hour) *> IO.sleep(2.minutes)
      ).map(
        assertEquals(_, List(60L -> Set(key("a"), key("b"))), clue = s"seed $n")
      )
    }
  }

  test("a switch ticks the new window, and the old one once more at most") {
    // The viewer reads the hour, then picks the week: the hour's roll ticks
    // once more, the readers ask for the week alone, and the next tick is the
    // week's.
    for {
      window <- Ref[IO].of(hour)
      ticks <- ticking((h, keys) =>
        window.get.flatMap(w => keys.traverse_(ask(h, _, w)))
      )(h =>
        ask(h, key("a"), hour) *> IO.sleep(30.seconds) *>
          window.set(week) *> ask(h, key("a"), week) *> IO.sleep(30.minutes)
      )
    } yield assertEquals(ticks.map(_._1), List(60L, 840L, 1680L))
  }

  test("a viewer's window picks when its key ticks") {
    for {
      hourly <- ticking()(h => ask(h, key("a"), hour) *> IO.sleep(1.hour))
      weekly <- ticking()(h => ask(h, key("a"), week) *> IO.sleep(1.hour))
    } yield {
      assertEquals(hourly.map(_._1), List(60L))
      assertEquals(weekly.map(_._1), List(840L))
    }
  }
}
