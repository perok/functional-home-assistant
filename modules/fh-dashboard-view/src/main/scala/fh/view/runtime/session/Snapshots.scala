package fh.view.runtime.session

import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.decide.{Shared, SourceKey, Viewer}
import fh.view.runtime.homeassistant.{HeldAnswer, StateStore}
import fh.view.runtime.render.{Renderer, VarEnv}
import fh.view.fetch.{
  FetchIdentity,
  FetchKey,
  FetchRequest,
  Providers,
  FetchSnapshot,
  Staged
}
import fh.view.model.{Access, SlotRead, Step}
import fs2.Stream
import org.typelevel.log4cats.Logger

/** What each dashboard has decided, and the versions a render reads: one step
  * per slug publishes them ([[stepFor]]), a send reads the newest
  * ([[snapshot]]), and what a decision or a render needs fetched is answered
  * here.
  */
private[runtime] final class Snapshots(
    stateStore: StateStore,
    site: LiveSite,
    sessions: Sessions,
    fetches: Option[Providers],
    // Of whose site they are, where the store is not this one's alone: it
    // knows each reader by a name.
    owner: String,
    logger: Logger[IO]
) {

  /** What `renderer` reads now: the snapshot its slug's step published last
    * ([[stepFor]]), never a newer store state, so a session's numbers only move
    * on. Before that step has published one (a start, a swap) it waits for it;
    * a renderer swapped out first, or an island gone from the site, whose step
    * has stopped, reads the store's newest, as its step's first would have
    * been.
    */
  def snapshot(live: LiveSlug, renderer: Renderer): IO[Shared] =
    snapshotFrom(live, renderer, 0L)

  /** [[snapshot]], once its step has reached `version`. */
  private def snapshotFrom(
      live: LiveSlug,
      renderer: Renderer,
      version: Long
  ): IO[Shared] = {
    def reads(at: Shared) = renderer.owns(at) && at.version >= version
    live.published.get.flatMap {
      case Some(at) if reads(at) => IO.pure(at)
      case _                     =>
        IO.race(
          live.published.discrete
            .collectFirst { case Some(at) if reads(at) => at }
            .compile
            .lastOrError,
          live.renderer.discrete
            .map(!_.rendererOf.exists(_ eq renderer))
            .merge(
              site.changes.map(!_.get(live.slug).exists(_ eq live))
            )
            .find(identity)
            .compile
            .drain
        ).flatMap {
          case Left(at) => IO.pure(at)
          case Right(_) => stateStore.current.map(renderer.shared)
        }
    }
  }

  /** The newest snapshot of each of `parts`, all at one version: every step
    * publishes every version of the store, each in its own time. By slug, a
    * failed dashboard's left out.
    */
  def together(parts: List[LiveSlug]): IO[Map[String, Shared]] = {
    def from(version: Long): IO[Map[String, Shared]] =
      parts
        .traverseFilter(live =>
          live.renderer.get
            .map(_.rendererOf)
            .flatMap(
              _.traverse(snapshotFrom(live, _, version).tupleLeft(live.slug))
            )
        )
        .flatMap { got =>
          val newest = got.map(_._2.version).maxOption.getOrElse(version)
          if (got.forall(_._2.version == newest)) IO.pure(got.toMap)
          else from(newest)
        }
    from(0L)
  }

  def snapshotOf(slug: String, renderer: Renderer): IO[Shared] =
    site.liveFor(slug).flatMap {
      case Some(live) => snapshot(live, renderer)
      case None       => stateStore.current.map(renderer.shared)
    }

  /** `snap` with what `walk` reaches decided: its result, and the version the
    * rest of the send reads, which raises on a fetch-reading decision the walk
    * did not reach.
    */
  def decided[A](renderer: Renderer, snap: Shared)(
      walk: Shared => A
  ): IO[(A, Shared)] = decidedAt(renderer, snap)(walk)

  /** [[decided]] for one session's step: what reads a variable is `viewer`'s.
    */
  def decidedFor[A](
      renderer: Renderer,
      snap: Shared,
      viewer: Viewer
  )(walk: Shared => A): IO[(A, Shared)] =
    decidedAt(renderer, snap.viewing(viewer))(walk)

  private def decidedAt[A](renderer: Renderer, snap: Shared)(
      walk: Shared => A
  ): IO[(A, Shared)] =
    renderer.decide(decisionAnswers) { run =>
      val at = snap.asking(run)
      walk(at) -> at
    }

  // A decision reads no viewer's variable (refused at build). The step gets
  // what a page asked first, so the next reads it from the snapshot.
  def decisionAnswers(reads: Set[SlotRead]): IO[FetchSnapshot] =
    answer(reads.toList, Map.empty).flatTap(got =>
      servedRenderers.flatMap { rs =>
        val deciding =
          reads.filter(r => rs.exists((_, _, d) => d.decidesBy(r.key)))
        hold(deciding, got)(stateStore.asked)
      }
    )

  // Asks again once they are held, as a rule a cache hit: a bucket that rolled
  // while the answer was on its way had its tick then, and an answer held with
  // no tick to come is never replaced, since nobody asks for what is held.
  private def hold(reads: Set[SlotRead], got: FetchSnapshot)(
      put: Map[FetchRequest, HeldAnswer] => IO[Unit]
  ): IO[Unit] =
    put(Snapshots.heldAnswers(reads, got)) *>
      IO.whenA(reads.nonEmpty)(answer(reads.toList, Map.empty).void)

  private def servedRenderers: IO[List[(String, LiveSlug, Renderer)]] =
    site.live
      .flatMap(
        _.toList.traverse((slug, live) =>
          live.renderer.get.map(_.rendererOf.map((slug, live, _)))
        )
      )
      .map(_.flatten)

  /** `keys` are about to move: each some decision reads is answered first, so
    * the step has the value with the change, but only while an open page shows
    * a reader of it. The answer of one nobody shows is dropped (ADR 0031).
    */
  def rolled(keys: List[FetchKey]): IO[Unit] =
    servedRenderers.flatMap { served =>
      val (deciding, plain) =
        keys.partition(k => served.exists((_, _, r) => r.decidesBy(k)))
      def shown(k: FetchKey): IO[Boolean] =
        served
          .filter(_._3.decidesBy(k))
          .existsM(on =>
            sessions.forSlug(on._1).flatMap(_.existsM(showsReader(on, k, _)))
          )
      IO.whenA(plain.nonEmpty)(stateStore.rolled(plain, Map.empty)) *>
        IO.whenA(deciding.nonEmpty)(
          deciding
            .filterA(shown)
            .flatMap { wanted =>
              val reads = wanted.collect { case FetchKey.Closed(q) =>
                SlotRead(q, Step.Json)
              }
              answer(reads, Map.empty)
                .flatMap(hold(reads.toSet, _)(stateStore.rolled(deciding, _)))
            }
            // Dropped, whoever shows one asks again.
            .handleErrorWith(e =>
              logger.error(e)("a rolled fetch could not be refreshed") *>
                stateStore.rolled(deciding, Map.empty)
            )
        )
    }

  /** Whether the page of `session` shows a card that reads one of `keys`. */
  def shows(session: Session, keys: Set[FetchKey]): IO[Boolean] =
    servedRenderers.flatMap(
      _.existsM(on => keys.toList.existsM(showsReader(on, _, session)))
    )

  private def showsReader(
      on: (String, LiveSlug, Renderer),
      key: FetchKey,
      session: Session
  ): IO[Boolean] = {
    val (slug, live, renderer) = on
    session.state
      .map(_.showing(slug))
      .flatMap(
        _.existsM(part =>
          snapshot(live, renderer)
            .map(renderer.showsReader(SourceKey.Fetch(key), part, _))
        )
      )
  }

  /** One dashboard's step over the store's frames ([[Renderer.step]]): it owns
    * the dashboard's decisions, publishes each frame's snapshot, and rings the
    * doorbell when the frame changed a key this dashboard reads. It decides
    * nothing for a session: each reads the snapshot's log itself, at its own
    * pull ([[Patches.resume]], ADR 0012).
    */
  def stepFor(
      slug: String,
      live: LiveSlug
  ): Stream[IO, Nothing] =
    live.renderer.discrete
      .switchMap {
        case RendererState.Failed(_) =>
          Stream.eval(stateStore.unwatch(owner + slug)).drain
        case RendererState.Ready(renderer) =>
          // Watched before the frames are subscribed, so a frame this step sees
          // is one the store logged for these reads.
          // Marked after the swap: a page the old renderer painted carries an
          // older number, and one this renderer painted first only repaints.
          Stream.eval(
            stateStore
              .changed(List(SourceKey.Dashboard(slug)))
              .flatMap(m => live.marked.set(Some(renderer.generation -> m))) *>
              stateStore
                .watch(owner + slug, renderer.watched)
                .flatMap(owed => IO.whenA(owed)(live.doorbell.update(_ + 1)))
          ) >>
            // Restarts per renderer: a `Shared` is one renderer's decisions.
            // Published before the ring, so a pull it wakes reads it.
            stateStore.frames
              .evalMapAccumulate(Option.empty[Shared]) {
                case (None, seed) =>
                  IO(renderer.shared(seed.state)).flatMap(first =>
                    live.published.set(Some(first)).as(Some(first) -> false)
                  )
                // Two writers number their versions in order and may publish
                // them in the other: `prev` read this one's keys in its log,
                // and rang for its own alone.
                case (held @ Some(prev), late)
                    if late.state.version <= prev.version =>
                  IO.pure(held -> renderer.reads(late.keys))
                case (Some(prev), frame) =>
                  IO(renderer.step(prev, frame)).flatMap(stepped =>
                    live.published
                      .set(Some(stepped.next))
                      .as(Some(stepped.next) -> stepped.read)
                  )
              }
              .evalMap((_, read) => IO.whenA(read)(live.doorbell.update(_ + 1)))
              .handleErrorWith(e => Stream.eval(failed(live, renderer, e)))
      }
      .drain
      .onFinalize(stateStore.unwatch(owner + slug))

  /** A step that raised publishes no more, and a page waits for every part it
    * has ([[together]]). So its island starts over as an edit would have it,
    * from the store as it is; one that cannot start shows why.
    */
  private def failed(
      live: LiveSlug,
      renderer: Renderer,
      e: Throwable
  ): IO[Unit] =
    live.published.get.map(_.exists(renderer.owns)).flatMap { started =>
      logger.error(e)(
        s"island '${live.slug}': a change could not be worked out, " +
          (if (started) "starting it over" else "and it cannot start")
      ) *>
        live.replace(
          renderer,
          if (started) RendererState.Ready(Renderer(renderer.validated))
          else RendererState.Failed(s"it could not start: $e")
        )
    }

  /** [[answer]] to `s`, which has the editor's too where its viewer is an
    * admin: the text is an admin's to read, whatever island asks of it.
    */
  def answerFor(
      s: PagePart,
      wanted: List[SlotRead],
      env: VarEnv
  ): IO[FetchSnapshot] =
    answered(
      s.fetches.filter(_ => Access.Admin.permits(s.viewer)).orElse(fetches),
      wanted,
      env
    )

  def answer(wanted: List[SlotRead], env: VarEnv): IO[FetchSnapshot] =
    answered(fetches, wanted, env)

  /** With no resolver wired only a render that reads a fetch raises, so a
    * dashboard without charts still works.
    */
  private def answered(
      by: Option[Providers],
      wanted: List[SlotRead],
      env: VarEnv
  ): IO[FetchSnapshot] =
    (by, wanted) match {
      case (Some(resolver), qs) if qs.nonEmpty =>
        FetchSnapshot
          .resolve(
            resolver,
            qs,
            env,
            FetchIdentity.Instance
          )
      // Keep the env: `FetchSnapshot.empty` would resolve declared values.
      case _ => IO.pure(FetchSnapshot.of(Map.empty, env))
    }
}

private[runtime] object Snapshots {

  /** The answers among `got` to `reads`, as the step holds them; a failed one
    * is the page's alone.
    */
  private def heldAnswers(
      reads: Set[SlotRead],
      got: FetchSnapshot
  ): Map[FetchRequest, HeldAnswer] =
    reads.iterator
      .filter(got.has)
      .map(r => r.fetch -> got.staged(r))
      .collect {
        case (q, s) if s.version != Staged.FailedVersion =>
          q -> HeldAnswer(s.value)
      }
      .toMap
}
