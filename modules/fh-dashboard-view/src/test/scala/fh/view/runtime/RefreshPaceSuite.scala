package fh.view.runtime

import cats.effect.IO
import cats.effect.kernel.Ref
import cats.effect.testkit.TestControl
import fh.view.build.DumpRefresh
import fh.view.testkit.DumpOnTimeout
import org.typelevel.log4cats.testing.StructuredTestingLogger

import scala.concurrent.duration.*

/** [[RefreshPace]], on a fake clock. */
class RefreshPaceSuite extends DumpOnTimeout {

  private def warnings(said: StructuredTestingLogger[IO]): IO[List[String]] =
    said.logged.map(_.toList.collect {
      case StructuredTestingLogger.WARN(msg, _, _) => msg
    })

  private def swap(moved: String*): IO[DumpRefresh.Result] =
    IO.pure(DumpRefresh.Swapped("1", Nil, moved.toList))

  test("a refresh waits out the gap after the last one ended, failed or not") {
    TestControl.executeEmbed(
      for {
        starts <- Ref[IO].of(Vector.empty[FiniteDuration])
        pace <- RefreshPace(StructuredTestingLogger.impl[IO]())
        start = IO.monotonic.flatMap(t => starts.update(_ :+ t))
        t0 <- IO.monotonic
        _ <- pace(start *> IO.sleep(5.seconds).as(DumpRefresh.Unchanged))
        _ <- pace(start *> IO.raiseError(new Exception("no"))).attempt
        _ <- pace(start.as(DumpRefresh.Unchanged))
        _ <- IO.sleep(RefreshPace.Gap * 2)
        asked <- IO.monotonic
        _ <- pace(start.as(DumpRefresh.Unchanged))
        ran <- starts.get
      } yield assertEquals(
        ran.toList.map(_ - t0),
        List(
          Duration.Zero,
          5.seconds + RefreshPace.Gap,
          5.seconds + RefreshPace.Gap * 2,
          asked - t0
        )
      )
    )
  }

  test("a home that keeps changing is one warning naming what moved most") {
    TestControl.executeEmbed {
      val said = StructuredTestingLogger.impl[IO]()
      for {
        pace <- RefreshPace(said)
        _ <- pace(swap("sensor_tv", "sensor_phone icon"))
        _ <- pace(swap("sensor_phone icon"))
        quiet <- warnings(said)
        _ <- pace(swap("sensor_phone icon"))
        loud <- warnings(said)
      } yield {
        assertEquals(quiet, Nil)
        assertEquals(loud.size, 1)
        assert(
          loud.head.contains("What moved: sensor_phone icon, sensor_tv"),
          clue = loud
        )
      }
    }
  }

  test("changes spread over hours, and unchanged refreshes, warn nobody") {
    TestControl.executeEmbed {
      val said = StructuredTestingLogger.impl[IO]()
      for {
        pace <- RefreshPace(said)
        _ <- (pace(swap("sensor_phone icon")) *> IO.sleep(31.minutes))
          .replicateA_(6)
        _ <- pace(IO.pure(DumpRefresh.Unchanged)).replicateA_(6)
        got <- warnings(said)
      } yield assertEquals(got, Nil)
    }
  }
}
