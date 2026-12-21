package fh.view.testkit

import cats.effect.IO
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeoutException
import munit.CatsEffectSuite

/** munit-cats-effect's IO timeout, which first prints what every fiber and
  * thread is doing. CI's timeouts hit a different suite each run and never
  * reproduce alone, so the moment of the timeout is the only evidence there is.
  * Placed before the library's transform, so it is the one that applies.
  */
trait DumpOnTimeout extends CatsEffectSuite:

  override def munitValueTransforms: List[ValueTransform] =
    dumpingIOTimeout :: super.munitValueTransforms

  private val dumpingIOTimeout = new ValueTransform(
    "IO, dumped on timeout",
    // Not `timeoutTo`: it cancels the test before its fallback runs, and a
    // cancelled fiber is gone from the snapshot.
    { case io: IO[?] =>
      IO.race(
        io,
        IO.sleep(munitIOTimeout) *>
          IO.blocking(System.err.println(DumpOnTimeout.dump(this))) *>
          IO.raiseError(
            new TimeoutException(s"test timed out after $munitIOTimeout")
          )
      ).map(_.merge)
        .unsafeToFuture()(using munitIORuntime)
    }
  )

object DumpOnTimeout:

  private def dump(suite: CatsEffectSuite): String =
    val fibers = suite.munitIORuntime.liveFiberSnapshot()
    val threads = ManagementFactory.getThreadMXBean.dumpAllThreads(true, true)
    val out = StringBuilder(
      s"=== ${suite.getClass.getName} timed out: fibers\n"
    )
    fibers.workers.foreach((worker, infos) =>
      if infos.nonEmpty then
        out ++= s"-- worker ${worker.index} (${worker.thread.getName})\n"
        infos.foreach(i => out ++= i.pretty ++= "\n")
    )
    out ++= "-- external\n"
    fibers.external.foreach(i => out ++= i.pretty ++= "\n")
    out ++= "=== threads\n"
    threads.foreach { t =>
      out ++= s"\"${t.getThreadName}\" ${t.getThreadState}"
      Option(t.getLockName).foreach(l => out ++= s" on $l")
      Option(t.getLockOwnerName).foreach(o => out ++= s" owned by \"$o\"")
      out ++= "\n"
      t.getStackTrace.foreach(f => out ++= s"    at $f\n")
    }
    out ++= s"=== end ${suite.getClass.getName}\n"
    out.result()
