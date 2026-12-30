package fh.view.runtime

import cats.effect.{IO, Resource}
import com.comcast.ip4s.port
import com.comcast.ip4s.host
import fh.view.runtime.http.LspBridge
import fh.view.testkit.{DumpOnTimeout, LspClient}
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.util.concurrent.{CompletableFuture, CompletionStage}
import scala.concurrent.duration.*

class LspSocketSuite extends DumpOnTimeout {

  private val Initialize =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":null,"capabilities":{}}}"""

  /** The language server's first message to a client that answers pings, as
    * every WebSocket does by itself.
    */
  private final class Client extends WebSocket.Listener {
    val answer = new CompletableFuture[String]
    override def onText(
        ws: WebSocket,
        data: CharSequence,
        last: Boolean
    ): CompletionStage[?] | Null = {
      val _ = answer.complete(data.toString)
      super.onText(ws, data, last)
    }
    override def onClose(
        ws: WebSocket,
        code: Int,
        reason: String
    ): CompletionStage[?] | Null = {
      val _ = answer.completeExceptionally(new Exception(s"closed: $code"))
      null
    }
    override def onError(ws: WebSocket, e: Throwable): Unit = {
      val _ = answer.completeExceptionally(e)
    }
  }

  // An author reading their page: minutes with nothing sent.
  test("a socket nobody writes on outlives the server's idle limit") {
    // A ping not answered before the next one closes the socket too, so the
    // interval is also how long a loaded machine may take over a pong.
    val idle = 4.seconds
    val served = for {
      ws <- Resource.eval(IO.blocking(os.temp.dir()))
      server <- ServerApp
        .listening(host"127.0.0.1", port"0")
        .withIdleTimeout(idle)
        .withHttpWebSocketApp(wsb =>
          HttpRoutes
            .of[IO] { case GET -> Root / "lsp" =>
              LspBridge
                .wsResponse(wsb, LspClient.pkls, ws, heartbeat = idle / 2)
            }
            .orNotFound
        )
        .build
    } yield server.address.getPort
    served.use { port =>
      val client = new Client
      for {
        socket <- IO.fromCompletableFuture(
          IO(
            HttpClient
              .newHttpClient()
              .newWebSocketBuilder()
              .buildAsync(URI.create(s"ws://127.0.0.1:$port/lsp"), client)
          )
        )
        _ <- IO.sleep(idle + 1.second)
        _ <- IO.fromCompletableFuture(
          IO(socket.sendText(Initialize, true))
        )
        answer <- IO
          .fromCompletableFuture(IO(client.answer))
          .timeout(30.seconds)
        _ <- IO(socket.abort())
      } yield assert(answer.contains("capabilities"), clue = answer)
    }
  }
}
