package fh.view.runtime.session

import cats.data.{NonEmptyList, OptionT}
import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.decide.{Shared, SourceKey, VarKey, Viewer, Viewing}
import fh.view.runtime.homeassistant.StateStore
import fh.view.runtime.http.{AssetCache, PageShell, PageWire}
import fh.view.runtime.render.{
  Addressed,
  Datastar,
  Patches,
  Renderer,
  SseFrame,
  VarEnv
}
import fh.view.FHError
import fh.view.fetch.FetchSnapshot
import fh.view.model.SignalId
import fs2.concurrent.Signal
import io.circe.Json
import org.http4s.*
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.Attribute

import PageWire.*

/** The steps a session takes ([[Session.run]]): its opening, a pull, a repaint
  * under a new renderer, and a change to its own variables. Each reads one
  * snapshot and answers the frames it owes; none knows of a stream.
  */
private[runtime] final class SessionSteps(
    stateStore: StateStore,
    site: LiveSite,
    snapshots: Snapshots,
    assets: AssetCache,
    healthy: Signal[IO, Boolean],
    logger: Logger[IO]
) {

  /** What this client is owed for the keys the step's newest snapshot's log
    * names after its position, which then moves to that snapshot: its log is
    * complete up to its own version. Nothing when the page has left `live`,
    * whose doorbell rang just before.
    *
    * Answers the frames it queued: [[Server.paced]] waits after a pull that
    * sent something.
    */
  def pull(
      live: LiveSlug,
      session: Session
  ): IO[List[SseFrame]] =
    session.run { was =>
      was
        .showing(live.slug)
        .fold(IO.pure(Session.Step(was, Nil, List.empty[SseFrame])))(part =>
          live.renderer.get
            .flatMap(installed =>
              swapAnswer(installed, part) match
                case Some(swap) =>
                  swap.map(st => Session.Step(st.next, st.frames, st.frames))
                case None => owed(live, installed, part)
            )
            .map(_.in(was))
        )
    }

  /** A session painted under no renderer this one can resume (an unpainted one)
    * repaints.
    */
  private def owed(
      live: LiveSlug,
      installed: RendererState,
      was: PagePart
  ): IO[Session.PartStep[List[SseFrame]]] =
    (for
      renderer <- OptionT.fromOption[IO](installed.rendererOf)
      at <- OptionT.liftF(snapshots.snapshot(live, renderer))
      if at.version > was.position
      s <- OptionT.liftF(checked(renderer, was))
    yield (renderer, s, at))
      .semiflatMap { (renderer, s, at) =>
        s.painter match
          case Painter.By(p, _) if p eq renderer.generation =>
            changed(live, renderer, s, at, s.processed).map {
              case (Nil, next)     => Session.Step(next, Nil, Nil)
              case (patches, next) =>
                // The number rides LAST, which makes it an ack: a client
                // echoing it applied what came before. Through `encode`, so it
                // merges with a trailing signal frame and stays a separate
                // event after an element one.
                val frames = Patches.encode(
                  patches :+ Addressed(PageWire.cursorPatch(next))
                )
                Session.Step(next, frames, frames)
            }
          case _ =>
            repaint(renderer.generation, renderer)(was)
              .map(st => Session.Step(st.next, st.frames, st.frames))
      }
      .getOrElse(Session.Step(was, Nil, Nil))

  /** What `s` is owed for every key the logs name after `from`, its own
    * sources' and the store's with what the step derived, at snapshot `at`; `s`
    * then has processed up to it. `lost`: `from` is where a page that missed a
    * send did reach.
    */
  private def changed(
      live: LiveSlug,
      renderer: Renderer,
      s: PagePart,
      at: Shared,
      from: Reached,
      lost: Boolean = false
  ): IO[(List[Addressed], PagePart)] = {
    val keys = at.log.since(from.store + 1) :::
      at.derived.since(from.store + 1) ::: s.log.since(from.own + 1)
    val viewer = renderer.viewer(s, at)
    val read =
      if (!renderer.reads(keys)) IO.pure(Nil)
      else
        Patches.resume(
          renderer,
          live.cache,
          keys,
          at,
          snapshots.decisionAnswers,
          snapshots.answer(_, viewer.env),
          viewer,
          from,
          lost = lost
        )
    read.map { patches =>
      val next = s.decided(viewer)
      patches -> next.copy(
        position = at.version,
        sent = if (patches.isEmpty) s.sent else Reached(at.version, next.own)
      )
    }
  }

  /** Runs [[Opening.ofPage]]. A stale theme or title is patched in front of a
    * resume or a repaint ([[PageShell.headPatches]]); a navigation, which
    * always repaints (its request has no cursor), carries its head in its
    * landing ([[Patches.landing]]). Either ends with the number of the snapshot
    * it read and the session-wide signals ([[PageWire.openingSignals]]): a
    * banner frame lost in flight is restated there too.
    */
  private def openingPatches(
      slug: String,
      live: LiveSlug,
      session: Session,
      req: Request[IO],
      navigated: Option[Navigated],
      back: Option[String],
      s: PagePart
  ): IO[Session.PartStep[SessionSteps.Opened]] =
    (
      live.renderer.get,
      healthy.get,
      live.marked.get,
      stateStore.version
    ).flatMapN { (installed, up, marked, newest) =>
      val cursor = PageWire.cursorOf(req)
      // A failed slug: the error page is a reload away.
      val opening = installed.rendererOf.fold(Opening.Reload) { r =>
        Opening
          .ofPage(
            r.reloadHash,
            cursor,
            NonEmptyList.one(
              Opening.Found(
                s,
                r.generation,
                marked.collect { case (by, m) if by eq r.generation => m }
              )
            ),
            newest
          )
          .head
      }
      def staleHead(renderer: Renderer): List[SseFrame] =
        if (cursor.exists(_.patchHash != renderer.patchHash))
          PageShell.headPatches(renderer, slug, assets.rewrite)
        else Nil
      def opened(
          renderer: Renderer,
          next: PagePart,
          head: List[SseFrame],
          frames: List[SseFrame]
      ): IO[Session.PartStep[Unit]] =
        session.haDown
          .set(Some(!up))
          .as(
            Session.Step(
              next,
              head ++ frames ++ (
                // With the variables: a stream that died between a press's
                // patch and its commit left them disagreeing.
                PageWire.openingSignals(
                  renderer,
                  next,
                  haDown = !up,
                  // The request's own can predate a Back committed since.
                  back.toList :+ PageWire.backAskOf(req)
                ) :: navigated.toList.map(_.landingSignals(renderer, next))
              ),
              ()
            )
          )
      // A forgotten session's own numbers start above the ones its page holds.
      val base = (s.painter, cursor.flatMap(_.sendOf(s.place))) match
        case (Painter.Unpainted, Some(e)) => s.copy(own = s.own max e.own)
        case _                            => s
      ((installed.rendererOf, opening) match
        case (Some(renderer), Opening.Resume(lost)) =>
          // No log names a forgotten session's choices, and its page's DOM can
          // be ahead of the values it echoes: a press's fill lands, the stream
          // dies before its commit (OracleSuite: Lose, Press, Forget). So every
          // variable is logged, and what each decides is sent again.
          val moved = s.painter match
            case Painter.Unpainted => renderer.vars.defaults.keys.toList
            case _                 => Nil
          for {
            at <- snapshots.snapshot(live, renderer)
            read <- changed(
              live,
              renderer,
              if (moved.isEmpty) base
              else base.ownEvent(moved.map(SourceKey.Var(_))),
              at,
              lost.getOrElse(base.processed),
              lost.isDefined
            )
            (patches, next) = read
            step <- opened(
              renderer,
              next.copy(
                sent = Reached(at.version, next.own),
                // A forgotten session's page, now this renderer's: what it
                // holds is what the logs name after its echo, whole.
                painter = (s.painter, lost) match
                  case (Painter.Unpainted, Some(e)) =>
                    Painter.By(renderer.generation, e)
                  case _ => next.painter
              ),
              staleHead(renderer),
              patches.map(_.patch.toSse)
            )
          } yield step
        case (Some(renderer), Opening.Repaint(reason)) =>
          for {
            _ <- logger.debug(s"$slug: the opening repaints ($reason)")
            snap <- snapshots.snapshot(live, renderer)
            viewer = renderer.viewer(base, snap)
            page <- pageAnswers(renderer, snap, viewer)
            (fragments, at) = page
            (head, frames) = navigated.fold(
              staleHead(renderer) -> Patches.repaint(
                renderer,
                at,
                Viewing(fragments)
              )
            ) { n =>
              val h = PageShell.head(renderer, slug, assets.rewrite, n.leaving)
              (h.sheets.toList ++ h.scripts.toList) -> Patches.landing(
                renderer,
                at,
                Viewing(fragments),
                h.elements + n.landedShell(renderer)
              )
            }
            step <- opened(
              renderer,
              base
                .decided(viewer)
                .painted(renderer.generation, snap.version),
              head,
              frames
            )
          } yield step
        case _ =>
          IO.pure(
            SessionSteps.reloaded(
              s,
              installed.rendererOf.fold[AnyRef](installed)(_.generation)
            )
          )
      ).map(
        SessionSteps.Opened.of(opening)
      )
    }

  /** The first step of a stream. A forgotten session's carried variables are
    * adopted first, so it keeps its tabs and its open popup, and a reconnect
    * does not orphan the dialog on screen. So is a session's that went on to
    * another dashboard than the page shows: its navigation never landed.
    */
  def opening(
      slug: String,
      live: LiveSlug,
      session: Session,
      req: Request[IO],
      served: Option[Renderer],
      navigated: Option[Navigated] = None
  )(was: SessionState): IO[Session.Step[SessionSteps.Opened]] =
    val page =
      if (was.innermost.slug == slug) was else was.startingOn(slug)
    served
      .fold(IO.pure(page.innermost)) { r =>
        checked(r, page.innermost)
          .flatMap(adoptCarriedVars(_, r, req))
          .flatMap { adopted =>
            warnAnomalies(r, r.vars.env(adopted.values)).as(adopted)
          }
      }
      .flatMap(
        openingPatches(slug, live, session, req, navigated, page.back, _)
      )
      .map(_.in(page))

  /** The page goes to `to`: what it leaves saved, and `target`'s opening. One
    * step, so nothing of the dashboard left is sent after it, and a page that
    * loses any of it still shows the other whole ([[opening]]). `from` is the
    * renderer of the one left, whose head the page has unless an edit's repaint
    * never reached it.
    */
  def navigate(
      session: Session,
      to: Navigation,
      live: LiveSlug,
      from: Renderer,
      target: Renderer
  )(s: SessionState): IO[Session.Step[Unit]] = {
    val leaving = s.innermost.painter match
      case Painter.By(stamp, _) if stamp.patchHash == from.patchHash =>
        Some(from)
      case _ => None
    val page = s.startingOn(to.slug)
    for {
      // Where a page load would open its variables, before the URL's choices.
      snap <- snapshots.snapshot(live, target)
      nav <- site.navOf(target)
      // The page's cursor and choices are the dashboard it leaves, so the
      // request carries only the query it opens at, and the opening repaints.
      opened <- opening(
        to.slug,
        live,
        session,
        to.openingRequest,
        Some(target),
        Some(Navigated(leaving, to, nav))
      )(
        page.put(
          page.innermost
            .copy(initialValues = target.initialValuesFor(snap.states))
        )
      )
    } yield Session.Step(
      opened.next,
      Datastar.script(to.leaveCall) :: opened.frames,
      ()
    )
  }

  /** A step under a renderer other than the one `s`'s page was painted under
    * answers as a swap: a reload when the head's unpatchable part moved
    * ([[Renderer.reloadHash]]: a theme script that ran cannot be undone) or to
    * or from the error page, which has no root; else the repaint. `None` when
    * the page is this renderer's, or not painted yet.
    */
  def swapAnswer(
      installed: RendererState,
      s: PagePart
  ): Option[IO[Session.PartStep[Unit]]] =
    val stamp: AnyRef = installed.rendererOf.fold(installed)(_.generation)
    (s.painter, installed.rendererOf) match
      case (Painter.Unpainted, _)                  => None
      case (Painter.By(p, _), _) if p eq stamp     => None
      case (Painter.Reloading(i), _) if i eq stamp =>
        Some(IO.pure(Session.Step(s, Nil, ())))
      case (Painter.By(p, _), Some(r)) if p.reloadHash == r.reloadHash =>
        Some(repaint(p, r)(s))
      case _ => Some(IO.pure(SessionSteps.reloaded(s, stamp)))

  private def repaint(
      prev: Renderer.Stamp,
      r: Renderer
  )(was: PagePart): IO[Session.PartStep[Unit]] = checked(r, was).flatMap { s =>
    // What is chosen NOW, not what this stream connected with: presses since
    // have moved the session's variables.
    snapshots
      .snapshotOf(s.slug, r)
      .flatMap { snap =>
        val viewer = r.viewer(s, snap)
        pageAnswers(r, snap, viewer).map { (fragments, shared) =>
          val head =
            if (prev.patchHash != r.patchHash)
              PageShell.headPatches(r, s.slug, assets.rewrite)
            else Nil
          val painted =
            Patches.repaint(r, shared, Viewing(fragments))
          val next = s
            .decided(viewer)
            .painted(r.generation, snap.version)
          Session.Step(
            next,
            head ++ painted ++
              // A value the edit refused is the declared one again, which the
              // page's committed signal and its URL mirror must follow.
              Option
                .when(s.values != was.values)(
                  Datastar.patchSignals(
                    VarKey.committedSignals(r.vars.committed(s.values))
                  )
                )
                .toList :+
              // The hashes as well: a swap can move them.
              PageWire.cursorSignals(r, next),
            ()
          )
        }
      }
  }

  /** The page's answers, and the version its render reads. */
  private def pageAnswers(
      renderer: Renderer,
      snap: Shared,
      viewer: Viewer
  ): IO[(FetchSnapshot, Shared)] =
    snapshots
      .decidedFor(renderer, snap, viewer)(
        renderer.fetchesForPage(_, viewer.env)
      )
      .flatMap((reads, shared) =>
        snapshots.answer(reads, viewer.env).map(_ -> shared)
      )

  /** Set a node variable for this viewer and send what it moves (issue #209,
    * [[commitVars]]).
    *
    * The untrusted value is checked ([[Renderer.refusals]]) before it is kept.
    * `None` drops the choice, so the variable holds what it opened at again.
    * Committed last even when no bytes moved: the commit ends the pending ask
    * (ADR 0025).
    */
  def setVar(
      renderer: Renderer,
      key: VarKey,
      chosen: Option[String]
  )(s: PagePart): IO[Session.PartStep[Unit]] = {
    val proposed = chosen.fold(s.vars - key)(v => s.vars + (key -> v))
    for {
      snap <- snapshots.snapshotOf(s.slug, renderer)
      viewer = renderer.viewer(s, snap)
      shown <- declarersShown(renderer, snap, viewer, List(key))
      _ <- IO.raiseWhen(
        (renderer.vars.readersOf(key).isEmpty &&
          renderer.vars.picksDecidedBy(key).isEmpty) || !shown(key)
      )(
        FHError.notFound(
          s"no node this viewer is shown reads the variable '${key.name}' declared on '${key.declarer}'"
        )
      )
      _ <- renderer.refusals(s.initialValues ++ proposed) match {
        case Nil     => IO.unit
        case refused =>
          IO.raiseError(FHError.badCondition(refused.mkString("; ")))
      }
      // Not `decided(viewer)`: what the check made is the pull's to log, at
      // a number after the one it reads from.
      step <- commitVars(renderer, s, proposed, List(key))
    } yield step
  }

  /** Back or Forward moved to `url`'s variables: each `.inHistory()` one (ADR
    * 0005) is read again as a page load reads it, a refused value dropped, and
    * whatever moved is re-rendered as a press would. One the entry does not
    * show has no parameter there to read, so it keeps its value: a popup
    * reopens as it was left.
    */
  def fromHistory(
      renderer: Renderer,
      url: Map[VarKey, String],
      back: Option[String]
  )(s: PagePart): IO[Session.PartStep[Unit]] = {
    val inHistory = renderer.vars.inHistory
    val (entry, refused) = renderer.adopt(
      s.initialValues,
      s.vars.filterNot((k, _) => inHistory(k)),
      url.view.filterKeys(inHistory).toMap
    )
    val absent =
      s.vars.filter((k, _) => inHistory(k) && !entry.contains(k))
    for {
      _ <- IO.whenA(refused.nonEmpty)(
        logger.warn(
          s"a history entry carried choices no reader takes, ignored: ${refused.mkString("; ")}"
        )
      )
      snap <- snapshots.snapshotOf(s.slug, renderer)
      shown <- declarersShown(
        renderer,
        snap,
        renderer.viewer(s.copy(vars = entry), snap),
        absent.keys.toList
      )
      proposed = entry ++ absent.filterNot((k, _) => shown(k))
      before = renderer.vars.committed(s.values)
      after = renderer.vars.committed(s.initialValues ++ proposed)
      step <- commitVars(
        renderer,
        s,
        proposed,
        after.keys.filter(k => before.get(k) != after.get(k)).toList,
        // Every history value with the token: the page compares them with the
        // entry.
        back.fold(Map.empty)(b =>
          VarKey.committedSignals(after.view.filterKeys(inHistory).toMap) +
            (PageWire.BackSignal -> Json.fromString(b))
        )
      )
    } yield step
  }

  /** Which of `keys` `viewer` is shown the declarer of. */
  private def declarersShown(
      renderer: Renderer,
      snap: Shared,
      viewer: Viewer,
      keys: List[VarKey]
  ): IO[Set[VarKey]] =
    snapshots
      .decidedFor(renderer, snap, viewer) { at =>
        val open = renderer.picks.chosen(at)
        keys.filter(k => renderer.picks.visibleNode(k.declarer, open, at)).toSet
      }
      .map(_._1)

  /** Keep `proposed`, already checked: `keys` are changes to this session's own
    * sources, logged at the next number and sent as any change is
    * ([[changed]]), with the HA changes already waiting. Unpaced. Committed
    * last even when no bytes moved: the commit ends the pending ask (ADR 0025).
    */
  private def commitVars(
      renderer: Renderer,
      s: PagePart,
      proposed: Map[VarKey, String],
      keys: List[VarKey],
      answer: Map[SignalId, Json] = Map.empty
  ): IO[Session.PartStep[Unit]] = {
    val before = renderer.vars.committed(s.values)
    val after = renderer.vars.committed(s.initialValues ++ proposed)
    val moved = keys.filter(k => before.get(k) != after.get(k))
    for {
      live <- site
        .liveFor(s.slug)
        .flatMap(
          _.liftTo[IO](LiveSite.notServed(s.slug))
        )
      at <- snapshots.snapshot(live, renderer)
      chosen = s.copy(vars = proposed)
      read <- changed(
        live,
        renderer,
        // A press of what is already chosen is no change.
        if (moved.isEmpty) chosen
        else chosen.ownEvent(moved.map(SourceKey.Var(_))),
        at,
        s.processed
      )
      (patches, next) = read
    } yield Session.Step(
      next,
      PageWire.commitFrames(
        patches,
        next,
        after.view.filterKeys(keys.toSet).toMap,
        answer
      ),
      ()
    )
  }

  /** `s` as `renderer` takes it ([[Renderer.recheck]]), where a session's
    * values meet a renderer: a dashboard edit while its stream was down misses
    * [[repaint]], so every such entry checks, and only once per renderer.
    */
  def checked(
      renderer: Renderer,
      s: PagePart
  ): IO[PagePart] = {
    val (ok, refused) = renderer.recheck(s)
    IO.whenA(refused.nonEmpty)(
      logger.warn(
        s"the dashboard changed under choices it no longer takes, reset: ${refused.mkString("; ")}"
      )
    ).as(ok)
  }

  /** A session this process forgot (a restart, a reap) would start at the
    * declared values and reset every bar on the opening frame. The reconnect
    * still carries what the server last committed, the page's URL and where the
    * page opened each variable a URL mirror compares to, so they are adopted
    * ([[PageWire.carriedVars]], [[PageWire.carriedInitials]]), each value under
    * the check every other entry passes: one stale value costs only its own
    * variable. Only into a session that painted nothing: a live session's
    * choices are all of them, since a commit can be lost with the stream it
    * rode, and a choice cleared while down is an absent key the page still
    * carries (OracleSuite: Press, Drop, Back reopened the popup).
    */
  private def adoptCarriedVars(
      s: PagePart,
      renderer: Renderer,
      req: Request[IO]
  ): IO[PagePart] =
    s.painter match
      case Painter.Unpainted =>
        val (opened, early) = renderer.adopt(
          Map.empty,
          Map.empty,
          PageWire
            .carriedInitials(req, renderer)
            .removedAll(s.initialValues.keys)
        )
        val starts = s.initialValues ++ opened
        val (kept, late) = renderer.adopt(
          starts,
          s.vars,
          PageWire.carriedVars(req, renderer).removedAll(s.vars.keys)
        )
        val refused = early ++ late
        IO.whenA(refused.nonEmpty)(
          logger.warn(
            s"a reconnect carried choices no reader takes, ignored: ${refused.mkString("; ")}"
          )
        ).as(s.copy(initialValues = starts, vars = kept))
      case _ => IO.pure(s)

  def warnAnomalies(renderer: Renderer, env: VarEnv): IO[Unit] =
    renderer.picks.selectionAnomalies(env).traverse_(w => logger.warn(w))
}

private[runtime] object SessionSteps {

  /** `s` told to reload while `installed` is. */
  def reloaded(
      s: PagePart,
      installed: AnyRef
  ): Session.PartStep[Unit] =
    Session.Step(
      s.copy(painter = Painter.Reloading(installed)),
      List(reloadPatch),
      ()
    )

  /** What a stream's opening sent: `dashboard.stream.open`'s attributes. A
    * phone reopening the app resumes a stream rather than loading the page, so
    * `dashboard.page.walk` never sees what it costs.
    */
  final case class Opened(
      sent: Opening,
      frames: Int,
      bytes: Long
  ) {
    def attributes: List[Attribute[?]] =
      val how = sent match
        case Opening.Resume(_)       => List(Attribute("fh.opening", "resume"))
        case Opening.Repaint(reason) =>
          List(
            Attribute("fh.opening", "repaint"),
            Attribute("fh.repaint.reason", reason.toString)
          )
        case Opening.Reload => List(Attribute("fh.opening", "reload"))
      how ++ List(
        Attribute("fh.frames", frames.toLong),
        Attribute("fh.bytes", bytes)
      )
  }

  object Opened {
    def of(sent: Opening)(
        step: Session.PartStep[Unit]
    ): Session.PartStep[Opened] =
      step.copy(answer =
        Opened(
          sent,
          step.frames.size,
          step.frames.map(_.bytes.size.toLong).sum
        )
      )
  }
}
