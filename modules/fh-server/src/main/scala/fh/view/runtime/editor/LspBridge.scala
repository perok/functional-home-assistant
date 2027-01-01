package fh.view.runtime.editor

import fh.view.telemetry.Logging
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.Queue
import cats.syntax.all.*
import fs2.{Chunk, CompositeFailure, Pipe, Pull, Stream}
import io.circe.Json
import org.http4s.Response
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.typelevel.log4cats.LoggerFactory

import java.io.IOException
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/** Bridges the browser's LSP client (bare JSON per WebSocket frame) to a
  * [[LanguageServer]] run as a subprocess per connection. Besides
  * `Content-Length` framing on the child's stdio, it names the workspace in the
  * client's `initialize` ([[withWorkspace]]) and has the server learn the
  * project first ([[LanguageServer.sync]]). The process dies with the socket,
  * as a resource of `send`.
  */
object LspBridge {

  // Ember closes a socket it has read nothing from for 60 s, and an author
  // reading a page sends nothing: the pongs are what it reads.
  private val Heartbeat = 20.seconds

  // Lines of its stderr to tell of a server that stopped.
  private val LastWords = 20

  def wsResponse(
      wsb: WebSocketBuilder2[IO],
      server: LanguageServer,
      workspace: os.Path,
      loggerFactory: LoggerFactory[IO] = Logging.console,
      heartbeat: FiniteDuration = Heartbeat
  ): IO[Response[IO]] =
    Queue.unbounded[IO, WebSocketFrame].flatMap { fromClient =>
      val log =
        loggerFactory.getLoggerFromName("fh.view.runtime.http.LspBridge")
      val receive: Pipe[IO, WebSocketFrame, Unit] =
        _.evalMap(fromClient.offer)
      val send: Stream[IO, WebSocketFrame] =
        Stream
          .fromQueueUnterminated(fromClient)
          .collect { case t: WebSocketFrame.Text => t.str }
          .through(
            session(
              server,
              workspace,
              l => log.debug(l),
              log.info(_),
              log.warn(_)
            )
          )
          .map(WebSocketFrame.Text(_))
      wsb.withHeartbeat(heartbeat).build(send, receive)
    }

  /** One process for the length of the stream: the client's JSON messages in,
    * the server's out. `PklEditorSupportSuite` drives this, not the socket. The
    * page knows only that its socket closed, so why is `failed`'s to tell.
    */
  private[view] def session(
      server: LanguageServer,
      workspace: os.Path,
      stderr: String => IO[Unit],
      started: String => IO[Unit] = _ => IO.unit,
      failed: String => IO[Unit] = _ => IO.unit
  ): Pipe[IO, String, String] = fromClient =>
    for {
      spawned <- Stream.eval(IO.monotonic)
      (proc, options) <- Stream.resource(
        server
          .launch(workspace)
          .toResource
          .flatMap(l => l.process.spawn[IO].map(_ -> l.options))
          .onError(e =>
            Resource.eval(failed(s"${server.name} did not start: $e"))
          )
      )
      said <- Stream.eval(Ref[IO].of(Vector.empty[String]))
      saidAll <- Stream.eval(Deferred[IO, Unit])
      synced <- Stream.eval(Deferred[IO, Unit])
      sync = Stream.emits(server.sync.toList) ++
        Stream.exec(synced.get.whenA(server.sync.isDefined))
      toStdin = fromClient
        .flatMap { m =>
          val sent =
            Stream.emit(withWorkspace(m, workspace, options))
          if (method(m).contains("initialized")) sent ++ sync else sent
        }
        .map(encodeFrame)
        .flatMap(Stream.chunk)
        .through(proc.stdin)
        // It reads no more, so it is ending: `ended` has why, and this would
        // cut that off.
        .handleErrorWith {
          case _: IOException => Stream.empty
          // The write's, and that of closing what it wrote to.
          case CompositeFailure(_: IOException, _) => Stream.empty
          case e                                   => Stream.raiseError[IO](e)
        }
      drainStderr = proc.stderr
        .through(fs2.text.utf8.decode)
        .through(fs2.text.lines)
        .filter(_.nonEmpty)
        .foreach(l => said.update(_.takeRight(LastWords - 1) :+ l) *> stderr(l))
        .onFinalize(saidAll.complete(()).void)
      ended =
        for {
          code <- proc.exitValue
          _ <- saidAll.get.timeoutTo(1.second, IO.unit)
          last <- said.get
          _ <- failed(
            (s"${server.name} stopped with exit code $code" +: last)
              .mkString("\n")
          ).unlessA(code == 0)
        } yield ()
      answered = IO.monotonic.flatMap(now =>
        started(s"${server.name} answered in ${(now - spawned).toMillis} ms")
      )
      message <- (proc.stdout.through(toFrames) ++ Stream.exec(
        ended
      )).zipWithIndex
        .evalMap((m, n) => answered.whenA(n == 0).as(m))
        .evalFilterNot(m =>
          IO.pure(LanguageServer.synced(m))
            .flatTap(synced.complete(()).whenA(_))
        )
        .concurrently(toStdin)
        .concurrently(drainStderr)
    } yield message

  private def method(message: String): Option[String] =
    io.circe.parser
      .parse(message)
      .toOption
      .flatMap(_.hcursor.get[String]("method").toOption)

  /** `initialize` with the workspace as its root and only folder, so the server
    * loads the project the build describes (`PklLspProject`): without a
    * declared folder it loads none, and resolves no package import.
    * `@codemirror/lsp-client` sends neither. Any other message passes as is.
    */
  private[runtime] def withWorkspace(
      message: String,
      workspace: os.Path,
      options: Json = Json.obj()
  ): String =
    io.circe.parser.parse(message).toOption match
      case Some(json)
          if json.hcursor
            .downField("method")
            .as[String]
            .contains("initialize") =>
        val uri =
          Json.fromString(workspace.toNIO.toUri.toString.stripSuffix("/"))
        json
          .deepMerge(
            Json.obj(
              "params" -> Json.obj(
                "rootUri" -> uri,
                "initializationOptions" -> options,
                "workspaceFolders" -> Json.arr(
                  Json.obj(
                    "uri" -> uri,
                    "name" -> Json.fromString(workspace.last)
                  )
                ),
                "capabilities" -> Json.obj(
                  "workspace" -> Json.obj("workspaceFolders" -> Json.True)
                )
              )
            )
          )
          .noSpaces
      case _ => message

  private def encodeFrame(json: String): Chunk[Byte] = {
    val body = json.getBytes(StandardCharsets.UTF_8)
    val header =
      s"Content-Length: ${body.length}\r\n\r\n"
        .getBytes(StandardCharsets.US_ASCII)
    Chunk.array(header) ++ Chunk.array(body)
  }

  // Only `Content-Length` is read; neither server sends another header.
  private def toFrames: Pipe[IO, Byte, String] = in => {
    def go(buf: Chunk[Byte], s: Stream[IO, Byte]): Pull[IO, String, Unit] =
      extract(buf) match {
        case Some((json, rest)) => Pull.output1(json) >> go(rest, s)
        case None               =>
          s.pull.uncons.flatMap {
            case Some((hd, tl)) => go(buf ++ hd, tl)
            case None           => Pull.done
          }
      }
    go(Chunk.empty, in).stream
  }

  private def extract(buf: Chunk[Byte]): Option[(String, Chunk[Byte])] = {
    val arr = buf.toArray
    val sep = indexOfSep(arr)
    if (sep < 0) None
    else {
      val header = new String(arr, 0, sep, StandardCharsets.US_ASCII)
      contentLength(header) match {
        case None => None // malformed header block; wait for more (defensive)
        case Some(len) =>
          val bodyStart = sep + 4
          if (arr.length - bodyStart < len) None
          else {
            val json =
              new String(arr, bodyStart, len, StandardCharsets.UTF_8)
            Some(
              (
                json,
                Chunk.array(arr, bodyStart + len, arr.length - bodyStart - len)
              )
            )
          }
      }
    }
  }

  private def indexOfSep(arr: Array[Byte]): Int = {
    var i = 0
    val end = arr.length - 3
    while (i < end) {
      if (
        arr(i) == 13 && arr(i + 1) == 10 && arr(i + 2) == 13 && arr(i + 3) == 10
      )
        return i
      i += 1
    }
    -1
  }

  private def contentLength(header: String): Option[Int] =
    header.linesIterator
      .map(_.trim)
      .collectFirst {
        case l if l.toLowerCase.startsWith("content-length:") =>
          l.drop("content-length:".length).trim
      }
      .flatMap(_.toIntOption)
}
