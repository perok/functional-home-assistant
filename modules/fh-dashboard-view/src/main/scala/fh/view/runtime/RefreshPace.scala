package fh.view.runtime

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.build.DumpRefresh
import org.typelevel.log4cats.Logger

import scala.concurrent.duration.*

/** Automatic dump refreshes, at least [[RefreshPace.Gap]] apart whatever asked
  * for them. A refresh that finds the home changed evaluates every dashboard,
  * seconds on a Pi, so a home that keeps changing is a warning naming what
  * moves.
  */
private[runtime] final class RefreshPace private (
    state: Ref[IO, RefreshPace.State],
    log: Logger[IO]
) {
  import RefreshPace.*

  /** Callers must serialize, as the watcher's one stream does. */
  def apply(refresh: IO[DumpRefresh.Result]): IO[Unit] =
    for {
      asked <- IO.monotonic
      last <- state.get.map(_.ended)
      _ <- last.traverse_(t => IO.sleep(t + Gap - asked))
      result <- refresh.guarantee(
        IO.monotonic.flatMap(t => state.update(_.copy(ended = Some(t))))
      )
      _ <- result match {
        case DumpRefresh.Swapped(_, _, moved) => swapped(moved)
        case _                                => IO.unit
      }
    } yield ()

  private def swapped(moved: List[String]): IO[Unit] =
    IO.monotonic
      .flatMap { now =>
        state.modify { s =>
          val recent =
            (now -> moved) :: s.swaps.filter((t, _) => now - t < Window)
          if (recent.size < Often) (s.copy(swaps = recent), None)
          else (s.copy(swaps = Nil), Some(recent.map(_._2)))
        }
      }
      .flatMap(_.traverse_(often => log.warn(warning(often))))
}

private[runtime] object RefreshPace {

  /** From the end of one refresh to the start of the next. */
  val Gap: FiniteDuration = 30.seconds

  /** This many changes within [[Window]] is a home that keeps changing. */
  val Often = 3
  val Window: FiniteDuration = 1.hour

  private case class State(
      ended: Option[FiniteDuration],
      swaps: List[(FiniteDuration, List[String])]
  )

  def apply(log: Logger[IO]): IO[RefreshPace] =
    Ref[IO].of(State(None, Nil)).map(new RefreshPace(_, log))

  /** The first few of `moved`, which lists every entity when a whole
    * integration comes or goes.
    */
  def summary(moved: List[String]): String =
    if (moved.isEmpty) "nothing a dashboard names"
    else {
      val (shown, more) = moved.splitAt(8)
      shown.mkString(", ") +
        (if (more.isEmpty) "" else s" and ${more.size} more")
    }

  private def warning(changes: List[List[String]]): String = {
    val byCount = changes.flatten
      .groupMapReduce(identity)(_ => 1)(_ + _)
      .toList
      .sortBy((name, n) => (-n, name))
      .map(_._1)
    s"the home changed ${changes.size} times within an hour, and every change " +
      s"evaluates all dashboards again. What moved: ${summary(byCount)}"
  }
}
