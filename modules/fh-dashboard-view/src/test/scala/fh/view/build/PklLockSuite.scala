package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import fh.view.testkit.TwoThreads

import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.*

/** An evaluation can fetch a package from a server in this very process
  * (`UseCaseSuite`), so whoever waits for the lock must not keep that server
  * from answering: it stalled every suite for a minute, until the fetch gave
  * up.
  */
class PklLockSuite extends munit.FunSuite {

  test("fibers waiting for the lock leave the threads to the others") {
    val held = new CountDownLatch(1)
    val answered = new CountDownLatch(1)
    TwoThreads {
      (for {
        holder <- IO
          .blocking(PklBuild.serialized {
            held.countDown()
            answered.await(10, SECONDS)
          })
          .start
        _ <- IO.blocking(held.await())
        waiting <- List.fill(8)(IO(PklBuild.serialized(())).start).sequence
        // Their chance to take every thread there is.
        _ <- IO.sleep(200.millis)
        _ <- IO(answered.countDown()).start
        inTime <- holder.joinWithNever
        _ <- waiting.traverse_(_.joinWithNever)
      } yield assert(inTime, "nothing ran while the lock was waited for"))
        .timeout(60.seconds)
        .unsafeRunSync()
    }
  }
}
