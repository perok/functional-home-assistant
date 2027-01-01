package fh.view.runtime.http

import api.homeassistant.ws.domain.HaUser
import scala.util.chaining.*
import cats.data.NonEmptyList
import cats.effect.{FiberIO, IO, Resource}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.FHError
import fh.view.model.PagePath
import fh.view.runtime.decide.{Shared, Viewing}
import fh.view.runtime.render.{Renderer, Sink}
import fh.view.runtime.session.{
  HaDownTold,
  LivePage,
  LiveSite,
  Reached,
  ServedPart,
  RendererState,
  Session,
  PagePart,
  SessionState,
  SessionSteps,
  Sessions,
  Snapshots,
  Tenure
}
import fh.view.telemetry.Meters
import fh.view.fetch.{Providers, FetchSnapshot}
import fs2.concurrent.Signal
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.Tracer

import java.nio.charset.StandardCharsets.UTF_8

/** A dashboard's document: rendered straight into the response, under a session
  * minted for it that its stream adopts.
  */
private[runtime] final class Pages(
    site: LiveSite,
    sessions: Sessions,
    snapshots: Snapshots,
    steps: SessionSteps,
    supervisor: Supervisor[IO],
    assets: AssetCache,
    healthy: Signal[IO, Boolean],
    windows: Server.SessionWindows,
    // What answers the page a session is minted for, by its `conn`.
    fetchesFor: String => IO[Option[Providers]],
    tracer: Tracer[IO],
    meters: Meters,
    logger: Logger[IO]
) {

  def pageResponse(
      path: PagePath,
      viewer: Option[HaUser],
      req: Request[IO]
  ): IO[Response[IO]] =
    site.pageOf(path).flatMap {
      case None       => PageShell.notServedPage(path.text, req)
      case Some(page) =>
        (page.served, page.inner.renderer.get, IO.randomUUID.map(_.toString))
          .flatMapN {
            case (_, RendererState.Failed(message), _) =>
              PageShell.errorPage(page.inner.slug, message, req)
            case (Some(parts), _, conn) =>
              fetchesFor(conn)
                .flatMap(fetches =>
                  PagePart.inward(
                    parts.zip(SessionState.on(page, viewer, fetches).parts)
                  )((on, part, outer) =>
                    opened(on, part.within(outer), req).map(p => p.state -> p)
                  )
                )
                .map(_.map(_._2))
                .flatMap(renderPage(page, _, conn, req))
            // One failed since the page was looked up.
            case (None, _, _) =>
              IO.raiseError(
                FHError.unavailable(
                  s"'${page.path.text}' is not live — reload the page"
                )
              )
          }
    }

  /** One part as the document paints it. The document is the first send, a
    * painting at the part's own first number.
    */
  private def opened(
      on: ServedPart,
      unpainted: PagePart,
      req: Request[IO]
  ): IO[Pages.Part] = {
    val renderer = on.renderer
    // The renderer's own snapshot: its number is below the marker of any
    // renderer installed after it.
    snapshots.snapshot(on.live, renderer).flatMap { snap =>
      // Narrowed to declarations: an undeclared URL key would become a
      // signal name in the opening frame. A refused one is dropped, not a
      // 400: a link outlives the layout it was copied from.
      val initialValues = renderer.initialValuesFor(snap.states)
      val (choices, refused) = renderer.adopt(
        initialValues,
        Map.empty,
        PageWire
          .varChoicesOf(req)
          .view
          .filterKeys(renderer.vars.defaults.contains)
          .toMap
      )
      val part = unpainted
        .copy(
          vars = choices,
          initialValues = initialValues,
          checkedBy = Some(renderer.generation)
        )
        .painted(renderer.generation, snap.version)
      val viewer = renderer.viewer(part, snap)
      for {
        _ <- IO.whenA(refused.nonEmpty)(
          logger.warn(
            s"a link carried choices no reader takes, ignored: ${refused.mkString("; ")}"
          )
        )
        // Decided before the head: the walk reaches decisions at once, where a
        // slot's answers it waits for below. The session starts with what they
        // decided; the walk's own are its alone.
        decided <- snapshots.decidedFor(renderer, snap, viewer)(
          renderer.fetchesForPage(_, viewer.env)
        )
        (reads, shared) = decided
        _ <- steps.warnAnomalies(renderer, part)
      } yield Pages.Part(
        renderer,
        part.decided(viewer),
        part.sent,
        shared,
        snapshots.answerFor(part, reads, viewer.env)
      )
    }
  }

  /** The document of a page. It mints this client's session: it is the first
    * send, and the numbers it was painted at are what its stream resumes from.
    */
  private def renderPage(
      page: LivePage,
      parts: NonEmptyList[Pages.Part],
      conn: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val inner = parts.last.renderer
    val editMode = req.uri.query.params.get("edit").contains("1")
    for {
      // Read once: the banner rendered and the value recorded as told must
      // agree, or the stream repeats it or skips a real change.
      live <- healthy.get
      navigable <- site.navOf(inner)
      head <- steps.headOf(inner)
      session <- Session
        .create(
          SessionState(
            parts.map(_.state),
            head = Some(head),
            nav = Some(navigable),
            haDown = Some(HaDownTold(!live, parts.head.sent.own))
          ),
          supervisor,
          logger
        )
      _ <- sessions.register(conn, session)
      _ <- sessions.reapAfter(
        supervisor,
        conn,
        session,
        Tenure.Fresh,
        windows.adoption
      )
      // Captured now: the walk runs when the body is pulled, after this `for`
      // returns, and would otherwise open its own trace (#75).
      parentSpan <- tracer.currentSpanContext
      restore = PageWire.Restore(
        conn,
        Some(
          PageWire.Cursor(
            head.reloadHash,
            head.patchHash,
            parts.toList.map(_.sent)
          )
        )
      )
      // Answered while the head goes out, so a cold chart's fetch overlaps
      // the browser fetching stylesheets (architecture §0). A
      // `CompletableFuture`, not a `Deferred`: the waiter is the synchronous
      // walk on a blocking thread. Cancelled with the body, or a walk parked
      // on it never wakes.
      fetching <- parts.traverse { part =>
        val pending =
          new java.util.concurrent.CompletableFuture[FetchSnapshot]()
        part.answers.attempt
          .flatMap { r =>
            IO {
              val _ = r.fold(pending.completeExceptionally, pending.complete)
            }
          }
          .onCancel(IO(pending.cancel(false)).void)
          .start
          .map((part, pending, _))
      }
      // The walk writes straight into the response body, so a render holds
      // one node rather than the page and the head arrives first. This
      // `IO.blocking` is why a suite that fetches documents runs on the real
      // clock: `TestControl` cannot run `readOutputStream`'s two blocking sides.
      body = fs2.io
        .readOutputStream[IO](Pages.PageChunkBytes) { os =>
          IO.blocking {
            // Buffered: each small write is a `synchronized` call into
            // `StreamEncoder`, 729 kB of churn per page open
            // (`RenderBench.pageWalkStreamUnbuffered` vs `pageWalkStream`).
            val w = new java.io.BufferedWriter(
              new java.io.OutputStreamWriter(os, UTF_8),
              Pages.PageChunkBytes
            )
            var painted = 0
            def paint(left: List[Pages.Pending])(sink: Sink): Unit =
              left match
                case Nil                      => ()
                case (part, pending, _) :: in =>
                  // Out of the buffer, or what is written waits for the
                  // answers too.
                  if (!pending.isDone) w.flush()
                  painted += part.renderer
                    .renderBodyInto(
                      sink,
                      part.shared,
                      Viewing(Pages.awaitAnswers(pending)),
                      paint(in)
                    )
                    .painted
            PageShell.pageInto(
              Sink.streaming(w),
              page.path,
              page.inner.slug,
              paint(fetching.toList),
              PageShell.moduleTags(
                parts.toList
                  .flatMap(p => p.renderer.modulesShown(p.shared))
                  .toSet,
                head.modules
              ),
              inner.themeColorTags,
              head,
              inner.scripts.map(assets.rewrite),
              Server.ingressPrefixOf(req),
              restore,
              editMode,
              haDown = !live,
              committed = PageWire.committed(
                parts.map(p => p.renderer -> p.state)
              ),
              initialValues = parts.toList
                .flatMap(p =>
                  PageShell.initialSeeds(p.renderer, p.state.initialValues)
                )
                .toMap,
              url = PageWire.pathOf(req),
              navigable = navigable
            )
            // Flush, not close: `readOutputStream` owns the stream.
            w.flush()
            painted.toLong
          }.flatMap { painted =>
            tracer.currentSpanOrNoop.flatMap(
              _.addAttribute(Attribute("fh.nodes", painted))
            ) *> meters.pageNodes.record(painted)
          }.pipe(walk =>
            tracer.childOrContinue(parentSpan)(
              tracer.span("dashboard.page.walk").surround(walk)
            )
          )
        }
        // A throw mid-walk is a bug (the walk is pure over a `Validated`), so
        // it is only logged.
        .onFinalizeCase {
          case Resource.ExitCase.Errored(e) =>
            logger.warn(e)(
              s"page render for '${page.path.text}' failed mid-walk"
            )
          case _ => IO.unit
        }
        .onFinalize(fetching.traverse_(_._3.cancel))
      resp <- Ok(body)
    } yield resp
      .withContentType(`Content-Type`(MediaType.text.html))
      .putHeaders(Server.Unbuffered)
  }
}

private[runtime] object Pages {

  /** A part of the page ready to be painted: `state` is what its session starts
    * with, `sent` the number it is painted at.
    */
  private final case class Part(
      renderer: Renderer,
      state: PagePart,
      sent: Reached,
      shared: Shared,
      answers: IO[FetchSnapshot]
  )

  /** One whose answers are on their way, and the fiber getting them. */
  private type Pending = (
      Part,
      java.util.concurrent.CompletableFuture[FetchSnapshot],
      FiberIO[Unit]
  )

  def awaitAnswers(
      pending: java.util.concurrent.CompletableFuture[FetchSnapshot]
  ): FetchSnapshot =
    try pending.join()
    catch {
      case e: java.util.concurrent.CompletionException =>
        throw Option(e.getCause).getOrElse(e)
    }

  /** `OutputStreamWriter`'s encoder flushes every 8 kB anyway. */
  val PageChunkBytes = 8192
}
