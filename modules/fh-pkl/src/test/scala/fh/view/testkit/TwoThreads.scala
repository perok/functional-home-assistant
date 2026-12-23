package fh.view.testkit

import cats.effect.unsafe.IORuntime

/** A runtime of two threads, as CI's machine has, that no other suite's work
  * can queue in front of.
  */
object TwoThreads:

  def apply[A](f: IORuntime ?=> A): A =
    val (threads, _, stop) =
      IORuntime.createWorkStealingComputeThreadPool(threads = 2)
    val runtime = IORuntime.builder().setCompute(threads, stop).build()
    try f(using runtime)
    finally runtime.shutdown()
