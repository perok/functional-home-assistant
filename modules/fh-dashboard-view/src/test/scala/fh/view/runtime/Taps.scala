package fh.view.runtime

import fh.view.runtime.render.SseFrame
import fh.view.runtime.session.{Outlet, Session}
import cats.effect.IO

/** An outlet attached to a session in place of a stream, so a suite can read
  * what its steps sent: a session with no stream sends nothing.
  */
object Taps {

  private[runtime] val outlets =
    java.util.Collections.synchronizedMap(
      new java.util.WeakHashMap[Session, Outlet]()
    )

  def attach(s: Session): IO[Unit] =
    Outlet.create.flatMap(o => s.attach(o) *> IO(outlets.put(s, o)).void)
}

extension (s: Session) {

  /** What this session's steps sent since the last call, through the outlet
    * [[Taps.attach]] gave it.
    */
  def takeSent: IO[List[SseFrame]] =
    IO(Option(Taps.outlets.get(s))).flatMap(
      _.fold(
        IO.raiseError(IllegalStateException("no tap on this session"))
      )(_.takeAll.map(_.toList))
    )
}
