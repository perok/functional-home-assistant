package fh.view.runtime

import fh.view.runtime.session.PageWire
import fh.view.runtime.http.PageStreams
import fh.view.runtime.render.SseFrame
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import fs2.Stream
import fs2.concurrent.SignallingRef

import scala.concurrent.duration.*

/** How a live stream ends (issue #89, ADR 0023). `PageStreams.untilRevoked`
  * sits between the stream and every other reason it stops, and getting it
  * wrong only fails to terminate: in `SessionLifecycleSuite` that reads as a
  * 31-second flake under load. `mergeHaltR` was that bug, waiting for a side
  * that never ends.
  */
class UntilRevokedSuite extends DumpOnTimeout {

  private val always: Stream[IO, Boolean] = Stream(true) ++ Stream.never[IO]

  private def event(id: String) = SseFrame.comment(id)

  /** The events end (a displaced session) while the rule holds, so the
    * revocation side never fires; the merge must still end.
    */
  test("the stream ends when its EVENTS end, even though the rule holds") {
    PageStreams
      .untilRevoked(always)(Stream.emit(event("a")))
      .compile
      .toList
      .timeout(60.seconds)
      .map(seen => assertEquals(seen.flatMap(_.comment), List("a")))
  }

  test("an interrupted stream ends too — the displacement path") {
    for {
      stop <- SignallingRef[IO].of(false)
      // Interrupted by the event having been read, not after a pause.
      events = (Stream.emit(event("a")) ++ Stream.exec(stop.set(true)) ++
        Stream.never[IO]).interruptWhen(stop)
      seen <- PageStreams
        .untilRevoked(always)(events)
        .compile
        .toList
        .timeout(60.seconds)
    } yield assertEquals(seen.flatMap(_.comment), List("a"))
  }

  /** The other direction, and the reason the merge is there at all. */
  test("a revoked rule ends the stream and says _reload last") {
    for {
      allowed <- SignallingRef[IO].of(true)
      events = Stream.emit(event("a")) ++ Stream.exec(allowed.set(false)) ++
        Stream.never[IO]
      seen <- PageStreams
        .untilRevoked(allowed.discrete)(events)
        .compile
        .toList
        .timeout(60.seconds)
    } yield {
      assertEquals(seen.head.comment, Some("a"))
      assertEquals(seen.last, PageWire.reloadPatch)
      assertEquals(seen.size, 2)
    }
  }

  test("a rule that never breaks never adds anything") {
    PageStreams
      .untilRevoked(always)(Stream.emits(List(event("a"), event("b"))))
      .compile
      .toList
      .timeout(60.seconds)
      .map(seen => assertEquals(seen.map(_.comment.get), List("a", "b")))
  }
}
