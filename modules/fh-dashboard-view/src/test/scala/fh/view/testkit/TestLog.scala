package fh.view.testkit

import cats.effect.IO
import fh.view.telemetry.Logging
import org.typelevel.log4cats.SelfAwareStructuredLogger

object TestLog {
  val log: SelfAwareStructuredLogger[IO] =
    Logging.console.getLoggerFromName("test")
}
