package fh.view.runtime.editor

import fh.view.telemetry.Logging
import cats.syntax.all.*
import cats.effect.{IO, Ref, Resource}
import com.comcast.ip4s.port
import com.comcast.ip4s.host
import fh.view.runtime.ServerApp
import fh.view.testkit.{DumpOnTimeout, LspClient}
import fs2.Stream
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

  test(
    "neither language server is given what this process has in its environment"
  ) {
    val ws = os.temp.dir()
    List(LanguageServer.Pkls(ws / "pkls"), LanguageServer.PklLsp(ws / "jar"))
      .traverse_(s =>
        s.launch(ws).map(_.process).map { started =>
          assert(!started.inheritEnv, clue = s)
          assertEquals(
            started.extraEnv.keySet -- Set("PATH", "XDG_CACHE_HOME"),
            Set(fh.view.build.PklLspProject.DescribedEnv)
          )
        }
      )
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
                .wsResponse(
                  wsb,
                  LspClient.pkls,
                  ws,
                  Logging.console,
                  heartbeat = idle / 2
                )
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

  /** What `server` is told to have failed with, of a client that only asks. */
  private def failure(
      server: LanguageServer,
      after: FiniteDuration = Duration.Zero
  ): IO[List[String]] =
    for {
      told <- Ref[IO].of(List.empty[String])
      _ <- (Stream.sleep_[IO](after) ++ Stream.emit(Initialize) ++
        Stream.never[IO])
        .through(
          LspBridge.session(
            server,
            os.temp.dir(),
            _ => IO.unit,
            failed = m => told.update(_ :+ m)
          )
        )
        .compile
        .drain
        .attempt
        .timeout(30.seconds)
      failed <- told.get
    } yield failed

  test("a language server that stops says why") {
    failure(LanguageServer.PklLsp(os.temp("no jar"))).map { failed =>
      assertEquals(failed.size, 1, clue = failed)
      assert(failed.head.contains("exit code 1"), clue = failed)
      assert(failed.head.contains("jarfile"), clue = failed)
    }
  }

  test("one that is written to while it stops still says why") {
    val stopping = os.temp(
      "#!/bin/sh\nexec <&-\necho 'out of memory' >&2\nsleep 1\nexit 3\n",
      perms = "rwx------"
    )
    failure(LanguageServer.Pkls(stopping), after = 300.millis).map { failed =>
      assertEquals(
        failed,
        List("pkls stopped with exit code 3\nout of memory")
      )
    }
  }

  test("a language server that does not start says why") {
    failure(LanguageServer.Pkls(os.temp("no program"))).map { failed =>
      assertEquals(failed.size, 1, clue = failed)
      assert(failed.head.contains("pkls did not start"), clue = failed)
    }
  }
}
