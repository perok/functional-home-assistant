package fh.view.runtime.http

import scala.util.chaining.*
import cats.effect.{IO, Resource}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.runtime.decide.{Shared, VarKey, Viewing}
import fh.view.runtime.render.{Renderer, Sink}
import fh.view.runtime.session.{
  LiveSite,
  LiveSlug,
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
import fh.view.fetch.FetchSnapshot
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
    tracer: Tracer[IO],
    meters: Meters,
    logger: Logger[IO]
) {

  def pageResponse(slug: String, req: Request[IO]): IO[Response[IO]] =
    site.liveFor(slug).flatMap {
      case None       => PageShell.notServedPage(slug, req)
      case Some(live) => pageFor(slug, live, req)
    }

  private def pageFor(
      slug: String,
      live: LiveSlug,
      req: Request[IO]
  ): IO[Response[IO]] =
    (live.renderer.get, IO.randomUUID.map(_.toString)).flatMapN {
      (state, conn) =>
        state match
          case RendererState.Failed(message) =>
            PageShell.errorPage(slug, message, req)
          case RendererState.Ready(renderer) =>
            // The renderer's own snapshot: its number is below the marker of
            // any renderer installed after it.
            snapshots
              .snapshot(live, renderer)
              .flatMap(pageOn(slug, renderer, conn, req))
    }

  private def pageOn(
      slug: String,
      renderer: Renderer,
      conn: String,
      req: Request[IO]
  )(snap: Shared): IO[Response[IO]] = {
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
    IO.whenA(refused.nonEmpty)(
      logger.warn(
        s"a link carried choices no reader takes, ignored: ${refused.mkString("; ")}"
      )
    ) *> renderPage(
      slug,
      renderer,
      conn,
      req,
      choices,
      initialValues,
      snap
    )
  }

  /** The dashboard document for a `Ready` slug. The document mints this
    * client's session: it is the first send, and the numbers it was painted at
    * are what its stream resumes from.
    */
  private def renderPage(
      slug: String,
      renderer: Renderer,
      conn: String,
      req: Request[IO],
      choices: Map[VarKey, String],
      initialValues: Map[VarKey, String],
      // What the document is walked at, and its number.
      snap: Shared
  ): IO[Response[IO]] = {
    // The document is the first send, a painting at its own first number.
    val opened = PagePart
      .on(slug)
      .copy(
        vars = choices,
        initialValues = initialValues,
        checkedBy = Some(renderer.generation)
      )
      .painted(renderer.generation, snap.version)
    val viewer = renderer.viewer(opened, snap)
    val env = viewer.env
    val editMode = req.uri.query.params.get("edit").contains("1")
    for {
      // Read once: the banner rendered and the value recorded as told must
      // agree, or the stream repeats it or skips a real change.
      live <- healthy.get
      navigable <- site.navOf(renderer)
      // Decided before the head: the walk reaches decisions at once, where a
      // slot's answers it waits for below. The session starts with what they
      // decided; the walk's own are its alone.
      decidedPage <- snapshots.decidedFor(renderer, snap, viewer)(
        renderer.fetchesForPage(_, env)
      )
      (reads, shared) = decidedPage
      session <- Session
        .create(
          SessionState.of(opened.decided(viewer)),
          supervisor,
          logger
        )
        .flatTap(_.haDown.set(Some(!live)))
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
      _ <- steps.warnAnomalies(renderer, env)
      restore = PageWire.Restore(
        conn,
        Some(
          PageWire.Cursor(
            renderer.reloadHash,
            renderer.patchHash,
            List(opened.sent)
          )
        )
      )
      // Answered while the head goes out, so a cold chart's fetch overlaps
      // the browser fetching stylesheets (architecture §0). A
      // `CompletableFuture`, not a `Deferred`: the waiter is the synchronous
      // walk on a blocking thread. Cancelled with the body, or a walk parked
      // on it never wakes.
      pending = new java.util.concurrent.CompletableFuture[FetchSnapshot]()
      fetch <- snapshots
        .answer(reads, env)
        .attempt
        .flatMap { r =>
          IO {
            val _ = r.fold(pending.completeExceptionally, pending.complete)
          }
        }
        .onCancel(IO(pending.cancel(false)).void)
        .start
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
            PageShell.pageInto(
              Sink.streaming(w),
              slug,
              sink => {
                // Out of the buffer, or the head waits for the answers too.
                if (!pending.isDone) w.flush()
                painted = renderer.renderPageInto(
                  sink,
                  shared,
                  Viewing(Pages.awaitAnswers(pending))
                )
              },
              PageShell.moduleTags(
                renderer.modulesShown(shared),
                renderer.modules
              ),
              renderer.themeColorTags,
              renderer.bannersTag,
              renderer.stylesheets.map(assets.rewrite),
              renderer.deferredStylesheets.map(assets.rewrite),
              renderer.scripts.map(assets.rewrite),
              renderer.inlineScripts,
              renderer.title,
              Server.ingressPrefixOf(req),
              restore,
              editMode,
              haDown = !live,
              committed = renderer.vars.committed(initialValues ++ choices),
              initialValues = PageShell.initialSeeds(renderer, initialValues),
              path = PageWire.pathOf(req),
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
            logger.warn(e)(s"page render for '$slug' failed mid-walk")
          case _ => IO.unit
        }
        .onFinalize(fetch.cancel)
      resp <- Ok(body)
    } yield resp
      .withContentType(`Content-Type`(MediaType.text.html))
      .putHeaders(Server.Unbuffered)
  }
}

private[runtime] object Pages {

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
