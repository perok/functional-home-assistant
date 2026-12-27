package fh.view.runtime

import cats.effect.{IO, Resource}
import fh.view.testkit.{DumpOnTimeout, FixtureEntries}
import org.http4s.Uri

import java.net.Socket
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*

/** No page load waits for a delayed ACK. The client is a plain socket: a
  * browser's and the JDK's hide when a byte arrived.
  */
class NoDelaySuite extends DumpOnTimeout {

  private val entry = FixtureEntries.cards

  private def connected(at: Uri): Resource[IO, Socket] =
    Resource.fromAutoCloseable(
      IO.blocking(Socket(at.host.get.value, at.port.get))
    )

  /** The longest wait between two reads of one page's bytes. */
  private def longestWait(socket: Socket, path: String): IO[FiniteDuration] =
    IO.blocking {
      socket.getOutputStream.nn.write(
        s"GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(UTF_8)
      )
      val in = socket.getInputStream.nn
      val buffer = new Array[Byte](1 << 16)
      val got = new java.io.ByteArrayOutputStream
      def ended = got.toString(UTF_8).nn.endsWith("\r\n0\r\n\r\n")
      var last = Option.empty[Long]
      var longest = 0L
      while !ended do
        val n = in.read(buffer)
        assert(n > 0, clue = got.toString(UTF_8))
        val now = System.nanoTime
        last.foreach(t => longest = longest.max(now - t))
        last = Some(now)
        got.write(buffer, 0, n)
      longest.nanos
    }

  test("a page's bytes do not wait for the client's delayed ACK") {
    TestServer.served(entry.dashboard, entry.entities).use { (_, at) =>
      connected(at).use { socket =>
        longestWait(socket, s"/d/${entry.dashboard.slug}")
          .replicateA(40)
          .map { waits =>
            // Without the option nearly all wait; a busy machine may stall a few.
            assert(waits.count(_ > 35.millis) < 5, clue = waits)
          }
      }
    }
  }
}
