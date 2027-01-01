package fh.view.fetch

import fh.view.testkit.DumpOnTimeout

import api.homeassistant.ws.domain.StatisticsPeriod
import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.history.{
  FetchIdentity,
  History,
  HistoryRequest,
  SeriesSource,
  Window
}
import fh.view.model.NodeId
import fs2.concurrent.SignallingRef
import io.circe.Json
import io.github.iltotore.iron.*

import java.time.Instant
import java.util.Base64
import scala.concurrent.duration.*

/** An answer starts its key's ticks; a tick logs the key and forgets its
  * requests, so only what is asked again keeps ticking (ADR 0031). On the fake
  * clock, which starts at the epoch.
  */
class RollsSuite extends DumpOnTimeout {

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

  /** History's answers, which hold until their bucket rolls. */
  private final class Asking(val rolls: Rolls, history: History) {
    def ask(k: FetchKey, w: Window): IO[Unit] =
      rolls
        .watched(HistoryRequest("sensor.t", w), List(k))(
          history.answer(FetchIdentity.Instance, "sensor.t", w)
        )
        .void
  }

  private def ask(h: Asking, k: FetchKey, w: Window) = h.ask(k, w)

  /** Runs `body` with the ticks on, and the seconds each tick came at with what
    * it logged. `reask` is what the readers a tick dirtied ask again.
    */
  private def ticking(
      reask: (Asking, List[FetchKey]) => IO[Unit] = (_, _) => IO.unit,
      seed: Option[String] = None
  )(body: Asking => IO[Unit]): IO[List[(Long, Set[FetchKey])]] =
    TestControl.executeEmbed(
      Rolls
        .create()
        .use(rolls =>
          for {
            h <- History.create(NoRows).map(Asking(rolls, _))
            log <- Ref[IO].of(List.empty[(Long, Set[FetchKey])])
            ticks <- rolls
              .ticks(keys =>
                IO.realTime.flatMap(t =>
                  log.update(_ :+ (t.toSeconds -> keys.toSet))
                ) *> reask(h, keys)
              )
              .start
            _ <- body(h)
            _ <- ticks.cancel
            logged <- log.get
          } yield logged
        ),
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

  private val request = FetchRequest("p", "a", Json.Null)

  test("an answer that holds while something is awaited rolls as that ends") {
    for {
      waits <- Ref[IO].of(0)
      answer = Answer(
        1L,
        Json.Null,
        Holds.While(waits.update(_ + 1) *> IO.sleep(5.seconds))
      )
      ticks <- ticking()(h =>
        List("a", "b", "a").traverse_(k =>
          h.rolls.watched(request, List(key(k)))(IO.pure(answer))
        ) *> IO.sleep(1.hour)
      )
      waited <- waits.get
    } yield {
      assertEquals(ticks, List(5L -> Set(key("a"), key("b"))))
      assertEquals(waited, 1)
    }
  }

  test("an answer that moved before anyone waited for it rolls at once") {
    for {
      has <- SignallingRef[IO].of(Json.Null -> 1L)
      ticks <- ticking()(h =>
        h.rolls.watched(request, List(key("a")))(
          Answer.of(has) <* has.set(Json.True -> 2L)
        ) *> IO.sleep(1.hour)
      )
    } yield assertEquals(ticks, List(0L -> Set(key("a"))))
  }

  test("one whose time was up before it came is asked for once more") {
    for {
      asked <- Ref[IO].of(0)
      slow = asked.updateAndGet(_ + 1).flatMap { n =>
        IO.sleep(5.seconds)
          .as(
            Answer(n.toLong, Json.Null, Holds.Until(Instant.ofEpochSecond(4)))
          )
      }
      got <- Ref[IO].of(0L)
      ticks <- ticking()(h =>
        h.rolls
          .watched(request, List(key("a")))(slow)
          .flatMap(a => got.set(a.version)) *> IO.sleep(1.hour)
      )
      times <- (asked.get, got.get).tupled
    } yield {
      assertEquals(times, (2, 2L))
      assertEquals(ticks, List(10L -> Set(key("a"))))
    }
  }

  test("one that always holds rolls never") {
    ticking()(h =>
      h.rolls.watched(request, List(key("a")))(
        IO.pure(Answer(1L, Json.Null, Holds.Always))
      ) *> IO.sleep(1.hour)
    ).map(assertEquals(_, Nil))
  }

  test("a failed one is asked again once it is no longer remembered") {
    ticking()(h =>
      h.rolls
        .watched(request, List(key("a")))(IO.raiseError(Exception("no")))
        .attempt *> IO.sleep(1.hour)
    ).map(assertEquals(_, List(30L -> Set(key("a")))))
  }
}
