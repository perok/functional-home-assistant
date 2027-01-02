package fh.view.runtime

import fh.view.runtime.http.PageStreams
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import cats.effect.kernel.Ref
import cats.effect.testkit.TestControl
import fs2.concurrent.SignallingRef

import scala.concurrent.duration.*

/** Step 9's send pacing ([[PageStreams.paced]]), on a fake clock. */
class PacedSuite extends DumpOnTimeout {

  private val gap = 100.millis

  /** When each pull ran, given what each pull sends. The first is the ring the
    * stream starts on; rings follow at `ringsAt`.
    */
  private def pullTimes(
      ringsAt: List[FiniteDuration],
      sends: Boolean,
      within: FiniteDuration = 1.second
  ): IO[List[FiniteDuration]] =
    TestControl.executeEmbed(
      for {
        rings <- SignallingRef[IO].of(0)
        times <- Ref[IO].of(Vector.empty[FiniteDuration])
        pull = IO.monotonic
          .flatMap(t => times.update(_ :+ t))
          .as(if (sends) List(PageStreams.keepAliveComment) else Nil)
        _ <- PageStreams
          .paced(rings.discrete.changes, gap)(pull, IO.unit)
          .compile
          .drain
          .background
          .use(_ =>
            IO.monotonic.flatMap { start =>
              ringsAt.foldLeft(IO.unit)((io, at) =>
                io *> IO.monotonic.flatMap(now =>
                  IO.sleep(start + at - now) *> rings.update(_ + 1)
                )
              ) *> IO.sleep(within)
            }
          )
        ran <- times.get
      } yield ran.toList.map(t => (t - ran.head).toMillis.millis)
    )

  test("rings in the gap after a send fold into one pull at its end") {
    pullTimes(List(10.millis, 20.millis, 30.millis), sends = true)
      .map(assertEquals(_, List(0.millis, gap)))
  }

  test("a pull that sent nothing leaves the next ring unpaced") {
    pullTimes(List(10.millis, 20.millis), sends = false)
      .map(assertEquals(_, List(0.millis, 10.millis, 20.millis)))
  }

  test("a ring after the gap has passed is pulled at once") {
    pullTimes(List(150.millis), sends = true)
      .map(assertEquals(_, List(0.millis, 150.millis)))
  }
}
