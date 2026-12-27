package fh.view.runtime.session

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all.*
import fh.view.runtime.decide.{Shared, SourceKey, VarKey, Viewer, Viewing}
import fh.view.runtime.homeassistant.StateStore
import fh.view.runtime.http.{AssetCache, PageShell, PageWire}
import fh.view.runtime.render.{
  Addressed,
  Datastar,
  PageHead,
  Patches,
  Renderer,
  SseFrame
}
import fh.view.FHError
import fh.view.fetch.FetchSnapshot
import fh.view.model.{NodeId, SignalId}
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

  /** What this client is owed on every part of `page` for the keys the logs
    * name after its position, as one send at one version
    * ([[Snapshots.together]]), so a value two parts show moves in both at once.
    * The versions are awaited before the step, not in it: a press must not wait
    * for them. Nothing when the page has left `page`.
    *
    * Answers the frames it queued: [[Server.paced]] waits after a pull that
    * sent something.
    */
  def pull(page: LivePage, session: Session): IO[List[SseFrame]] =
    snapshots
      .together(page.parts.toList)
      .flatMap(at =>
        session.run { was =>
          if (was.slugs != page.slugs)
            IO.pure(Session.Step(was, Nil, List.empty[SseFrame]))
          else
            page.parts
              .traverse(_.renderer.get)
              .flatMap(owed(page, _, at, was))
              .map(st => st.copy(answer = st.frames))
        }
      )

  /** The outermost part to be painted anew, or told to reload, is, with those
    * in it; the ones around it are sent what changed.
    */
  private def owed(
      page: LivePage,
      installed: NonEmptyList[RendererState],
      at: Map[String, Shared],
      was: SessionState
  ): IO[Session.Step[Unit]] = {
    val anew = installed
      .zip(was.parts)
      .toList
      .find((st, part) =>
        st.rendererOf.forall(r => !part.paintedBy(r.generation)) &&
          // Failed before anything was painted: the opening told it to reload.
          !(st.rendererOf.isEmpty && part.painter == Painter.Unpainted)
      )
    val going = page.parts
      .zip(installed)
      .zip(was.parts)
      .toList
      .takeWhile((_, part) => anew.forall(_._2.place > part.place))
    for {
      moved <- going.traverseFilter { case ((live, st), part) =>
        (st.rendererOf, at.get(live.slug)).tupled
          .filter((r, snap) => r.owns(snap) && snap.version > part.position)
          .traverse((r, snap) =>
            checked(r, part)
              .flatMap(s => changed(live, r, s, snap, s.processed))
          )
      }
      next = moved.foldLeft(was)((s, m) => s.put(m._2))
      sent = moved.collect { case (patches, part) if patches.nonEmpty => part }
      // The numbers ride LAST, which makes them an ack: a client echoing them
      // applied what came before. Through `encode`, so they merge with a
      // trailing signal frame and stay a separate event after an element one.
      frames = Patches.encode(
        moved.flatMap(_._1) ++
          PageWire.cursorPatch(sent).map(Addressed(_)).toList
      )
      step <- anew.fold(IO.pure(Session.Step(next, Nil, ())))((st, part) =>
        swapAnswer(st, next, part).getOrElse(repaintFrom(part.place, next))
      )
    } yield step.copy(frames = frames ++ step.frames)
  }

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

  /** The first step of a stream, and of a navigation: [[Opening.ofPage]] run.
    *
    * A forgotten session's carried variables are adopted first, so it keeps its
    * tabs and its open popup, and a reconnect does not orphan the dialog on
    * screen. So is a session's that went on to another page than this one: its
    * navigation never landed.
    *
    * A stale theme or title is patched in front of what the parts are sent
    * ([[PageShell.headPatches]]); a navigation carries its head in the landing
    * of the parts it repaints ([[Opening.ofNavigation]], [[Patches.landing]]).
    * Either ends with the numbers of the snapshots it read and the session-wide
    * signals ([[PageWire.openingSignals]]): a banner frame lost in flight is
    * restated there too.
    */
  def opening(
      page: LivePage,
      session: Session,
      req: Request[IO],
      navigated: Option[Navigated] = None
  )(was: SessionState): IO[Session.Step[SessionSteps.Opened]] =
    val base =
      if (was.slugs == page.slugs && was.path == page.path) was
      else was.startingOn(page)
    page.served
      .flatMap {
        // A failed slug: the error page is a reload away.
        case None         => reload(base).map(Opening.Reload -> _)
        case Some(served) =>
          for {
            parts <- PagePart
              .inward(served.zip(base.parts))((on, part, outer) =>
                checked(on.renderer, part.within(outer))
                  .flatMap(adoptCarriedVars(_, on.renderer, req))
                  .flatTap(warnAnomalies(on.renderer, _))
                  .tupleRight(())
              )
              .map(_.map(_._1))
            up <- healthy.get
            found <- served.zip(parts).traverse { (on, s) =>
              val by = on.renderer.generation
              on.live.marked.get.map(m =>
                Opening.Found(s, by, m.collect { case (`by`, n) => n })
              )
            }
            newest <- stateStore.version
            openings =
              if (navigated.isDefined) Opening.ofNavigation(found)
              else
                Opening.ofPage(
                  served.last.renderer.reloadHash,
                  PageWire.cursorOf(req),
                  found,
                  newest
                )
            step <-
              if (openings.exists(_ == Opening.Reload))
                reload(base.copy(parts = parts))
              else
                opened(
                  served,
                  base.copy(parts = parts),
                  openings,
                  up,
                  req,
                  navigated
                ) <* session.haDown.set(Some(!up))
          } yield SessionSteps.of(openings) -> step
      }
      .map((sent, step) => SessionSteps.Opened.of(sent)(step))

  private def opened(
      served: NonEmptyList[ServedPart],
      was: SessionState,
      openings: NonEmptyList[Opening],
      up: Boolean,
      req: Request[IO],
      navigated: Option[Navigated]
  ): IO[Session.Step[Unit]] = {
    val slug = was.innermost.slug
    val cursor = PageWire.cursorOf(req)
    val page = PageHead(served.map(_.renderer))
    for {
      sent <- served.zip(was.parts).zip(openings).traverse {
        case ((on, s), opening) =>
          val echoed = cursor.flatMap(_.sendOf(s.place))
          // A forgotten session's own numbers start above the ones its page
          // holds.
          val base = (s.painter, echoed) match
            case (Painter.Unpainted, Some(e)) => s.copy(own = s.own max e.own)
            case _                            => s
          opening match
            case Opening.Resume(lost) => resumed(on, base, lost)
            case Opening.Repaint(why) =>
              logger.debug(s"${s.slug}: the opening repaints ($why)") *>
                painting(on, base).map(_.map(Left(_)))
            // Asked above: a reload is the whole page's.
            case Opening.Reload => IO.pure(s -> Right(Nil))
      }
      next = was.copy(parts = sent.map(_._1))
      shown = served.map(_.renderer).zip(next.parts)
      painted = sent.toList.flatMap(_._2.left.toOption)
      hole = SessionSteps.holeOf(served.map(_.renderer), painted.size)
      (head, frames) = navigated match
        case Some(n) =>
          val h = PageShell.head(page, slug, assets.rewrite, n.leaving)
          (h.sheets.toList ++ h.scripts.toList) -> Patches.landing(
            // None where the page goes up to an island that shows nothing by
            // default, whose hole is emptied.
            painted,
            hole,
            h.elements + n.landedShell(served.map(_.renderer))
          )
        case None =>
          val stale = cursor.exists(_.patchHash != page.patchHash)
          (if (stale) PageShell.headPatches(page, slug, assets.rewrite)
           else Nil) -> NonEmptyList
            .fromList(painted)
            .toList
            .flatMap(Patches.repaint(_, hole))
    } yield Session.Step(
      next,
      head ++ sent.toList.flatMap(_._2.getOrElse(Nil)) ++ frames ++ (
        // With the variables: a stream that died between a press's patch and
        // its commit left them disagreeing.
        PageWire.openingSignals(
          shown,
          haDown = !up,
          // The request's own can predate a Back committed since.
          was.back.toList :+ PageWire.backAskOf(req)
        ) :: navigated.toList.map(_.landingSignals(shown))
      ),
      ()
    )
  }

  /** What a part whose page can be resumed is sent. */
  private def resumed(
      on: ServedPart,
      s: PagePart,
      lost: Option[Reached]
  ): IO[(PagePart, Either[Patches.Painting, List[SseFrame]])] = {
    val renderer = on.renderer
    // No log names a forgotten session's choices, and its page's DOM can be
    // ahead of the values it echoes: a press's fill lands, the stream dies
    // before its commit (OracleSuite: Lose, Press, Forget). So every variable
    // is logged, and what each decides is sent again.
    val moved = s.painter match
      case Painter.Unpainted => renderer.vars.keys.toList
      case _                 => Nil
    for {
      at <- snapshots.snapshot(on.live, renderer)
      read <- changed(
        on.live,
        renderer,
        if (moved.isEmpty) s else s.ownEvent(moved.map(SourceKey.Var(_))),
        at,
        lost.getOrElse(s.processed),
        lost.isDefined
      )
      (patches, next) = read
    } yield next.copy(
      sent = Reached(at.version, next.own),
      // A forgotten session's page, now this renderer's: what it holds is what
      // the logs name after its echo, whole.
      painter = (s.painter, lost) match
        case (Painter.Unpainted, Some(e)) => Painter.By(renderer.generation, e)
        case _                            => next.painter
    ) -> Right(patches.map(_.patch.toSse))
  }

  /** `s` painted anew by what serves it, and what that takes. */
  private def painting(
      on: ServedPart,
      s: PagePart
  ): IO[(PagePart, Patches.Painting)] =
    for {
      snap <- snapshots.snapshot(on.live, on.renderer)
      viewer = on.renderer.viewer(s, snap)
      page <- pageAnswers(on.renderer, snap, viewer)
      (fragments, shared) = page
    } yield s
      .decided(viewer)
      .painted(on.renderer.generation, snap.version) ->
      Patches.Painting(on.renderer, shared, Viewing(fragments))

  /** The page goes to `to`: what it leaves saved, and `target`'s opening. The
    * outermost parts both pages are in stay ([[SessionState.goingTo]]), told of
    * the new path and, on a Back, moved to the entry's variables; that can be
    * all of them, going up or to what is shown by default. One step, so nothing
    * of the page left is sent after it, and a page that loses any of it still
    * shows the other whole ([[opening]]). `from` is what served the one left,
    * whose head the page has unless an edit's repaint never reached it.
    */
  def navigate(
      session: Session,
      to: Navigation,
      target: LivePage,
      from: NonEmptyList[ServedPart],
      serving: NonEmptyList[ServedPart]
  )(s: SessionState): IO[Session.Step[Unit]] = {
    val left = s.parts.toList
    val asPainted = s.slugs == from.map(_.live.slug) &&
      s.parts.zip(from).forall { (part, on) =>
        part.painter match
          case Painter.By(stamp, _) => stamp.patchHash == on.renderer.patchHash
          case _                    => false
      }
    // Only what this page shows as it is served now, or its DOM is not the one
    // the target's part would start from.
    val kept = left
      .zip(serving.toList)
      .takeWhile((part, on) =>
        part.slug == on.live.slug && part.paintedBy(on.renderer.generation)
      )
      .size
    val page = s.goingTo(target, kept)
    val entry = Option.unless(to.push)(PageWire.varChoicesOf(to.query))
    // An island that holds none has ids that say nothing of whose they are, so
    // where it stays, the page being all it was, so does every param.
    val params =
      if (kept == left.size && kept == serving.size)
        List(VarKey.ParamPrefix)
      else
        serving.toList
          .take(kept)
          .map(VarKey.ParamPrefix + _.renderer.validated.dashboard.idPrefix)
    for {
      moved <- PagePart.inward(serving.zip(page.parts)) { (on, part, outer) =>
        if (part.place < kept)
          val now = part.within(outer)
          entry
            .fold(IO.pure(now))(atEntry(on.renderer, _, now))
            .flatMap(commitVars(on.renderer, left(part.place), _))
            .map(step => step.next -> step.frames)
        else
          // Where a page load would open its variables, before the URL's
          // choices.
          snapshots
            .snapshot(on.live, on.renderer)
            .map(snap =>
              part.copy(initialValues =
                on.renderer.initialValuesFor(snap.states)
              ) -> Nil
            )
      }
      nav <- site.navOf(serving.last.renderer)
      // The page's cursor and choices are of the page it leaves, so the
      // request carries only the query it opens at, and the opening repaints.
      opened <- opening(
        target,
        session,
        to.openingRequest,
        Some(
          Navigated(
            Option.when(asPainted)(PageHead(from.map(_.renderer))),
            to,
            target.path,
            nav
          )
        )
      )(page.copy(parts = moved.map(_._1)))
    } yield Session.Step(
      opened.next,
      Datastar.script(to.leaveCall(params)) ::
        SessionSteps.commitsLast(moved.toList.map(_._2)) ++ opened.frames,
      ()
    )
  }

  /** A step on `part` under a renderer other than the one its DOM was painted
    * under answers as a swap: a reload when the head's unpatchable part moved
    * ([[Renderer.reloadHash]]: a theme script that ran cannot be undone) or to
    * or from the error page, which has no root; else the repaint. `None` when
    * the DOM is this renderer's, or not painted yet.
    */
  def swapAnswer(
      installed: RendererState,
      was: SessionState,
      part: PagePart
  ): Option[IO[Session.Step[Unit]]] =
    val stamp = SessionSteps.stampOf(installed)
    part.painter match
      case Painter.Unpainted                  => None
      case Painter.By(p, _) if p eq stamp     => None
      case Painter.Reloading(i) if i eq stamp =>
        Some(IO.pure(Session.Step(was, Nil, ())))
      case Painter.By(p, _)
          if installed.rendererOf.exists(_.reloadHash == p.reloadHash) =>
        Some(repaintFrom(part.place, was))
      case _ => Some(reload(was))

  /** The page told to reload, once for what serves it now. */
  private def reload(was: SessionState): IO[Session.Step[Unit]] =
    was.parts
      .traverse(part =>
        site
          .liveFor(part.slug)
          .flatMap(_.traverse(_.renderer.get))
          .map(st =>
            part.copy(painter =
              Painter.Reloading(st.fold[AnyRef](part)(SessionSteps.stampOf))
            )
          )
      )
      .map(parts =>
        Session.Step(was.copy(parts = parts), List(reloadPatch), ())
      )

  /** The part at `place` painted anew, with those in it. A reload where the
    * path no longer shows the same islands.
    */
  private def repaintFrom(
      place: Int,
      was: SessionState
  ): IO[Session.Step[Unit]] =
    site
      .pageOf(was.path)
      .flatMap(_.filter(_.slugs == was.slugs).flatTraverse(_.served))
      .flatMap {
        case None         => reload(was)
        case Some(served) =>
          for {
            // What is chosen NOW, not what this stream connected with: presses
            // since have moved the session's variables.
            painted <- PagePart.inward(
              served.zip(was.parts).toList.drop(place)
            )((on, part, outer) =>
              checked(on.renderer, part.within(outer)).flatMap(painting(on, _))
            )
            next = painted.map(_._1).foldLeft(was)(_.put(_))
            page = PageHead(served.map(_.renderer))
            stale = served.zip(was.parts).exists { (on, part) =>
              part.painter match
                case Painter.By(p, _) => p.patchHash != on.renderer.patchHash
                case _                => false
            }
            // Whatever moved them, the edit having refused a value or declared
            // another default, the page's committed signals and their URL
            // mirrors must follow.
            held = served
              .zip(next.parts)
              .toList
              .drop(place)
              .map((on, part) => on.renderer.vars.committed(part.values))
          } yield Session.Step(
            next,
            (if (stale)
               PageShell.headPatches(page, was.innermost.slug, assets.rewrite)
             else Nil) ++
              NonEmptyList
                .fromList(painted.map(_._2))
                .toList
                .flatMap(
                  Patches.repaint(
                    _,
                    SessionSteps.holeOf(served.map(_.renderer), painted.size)
                  )
                ) ++
              held
                .map(c => Datastar.patchSignals(VarKey.committedSignals(c))) :+
              // The hashes as well: a swap can move them.
              PageWire.cursorSignals(page, next.parts),
            ()
          )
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

  /** This viewer's choice of `key`, on each of the parts `page` in turn: made
    * on the one declaring it ([[setVar]]), followed by those in it that see it.
    */
  def choose(key: VarKey, chosen: Option[String])(
      page: List[(Renderer, PagePart)],
      renderer: Renderer,
      s: PagePart,
      outer: Option[PagePart]
  ): IO[Session.PartStep[Unit]] = {
    val now = s.within(outer)
    if (renderer.vars.defaults.contains(key))
      setVar(renderer, key, chosen, page.exists(_._1.vars.isRead(key)))(now)
    else if (renderer.vars.moved(s.values, now.values).isEmpty)
      IO.pure(Session.StepOf(now, Nil, ()))
    else commitVars(renderer, s, now)
  }

  /** Set a node variable of this part for this viewer and send what it moves
    * (issue #209, [[commitVars]]). `read`: by some part of the page.
    *
    * The untrusted value is checked ([[Renderer.refusals]]) before it is kept.
    * `None` drops the choice, so the variable holds what it opened at again.
    * Committed last even when no bytes moved: the commit ends the pending ask
    * (ADR 0025).
    */
  private def setVar(
      renderer: Renderer,
      key: VarKey,
      chosen: Option[String],
      read: Boolean
  )(s: PagePart): IO[Session.PartStep[Unit]] = {
    val proposed = chosen.fold(s.vars - key)(v => s.vars + (key -> v))
    for {
      snap <- snapshots.snapshotOf(s.slug, renderer)
      viewer = renderer.viewer(s, snap)
      shown <- declarersShown(renderer, snap, viewer, List(key))
      _ <- IO.raiseUnless(read && shown(key))(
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
      step <- commitVars(renderer, s, s.copy(vars = proposed), Set(key))
    } yield step
  }

  /** Back or Forward moved to `url`'s variables: each `.inHistory()` one (ADR
    * 0005) is read again as a page load reads it, a refused value dropped, and
    * whatever moved is re-rendered as a press would. One the entry does not
    * show has no parameter there to read, so it keeps its value: a popup
    * reopens as it was left. Run for each part of the page, each `outer` as the
    * one before left it; the outermost, whose frames go last
    * ([[SessionSteps.commitsLast]]), answers.
    */
  def fromHistory(
      renderer: Renderer,
      url: Map[VarKey, String],
      back: Option[String]
  )(s: PagePart, outer: Option[PagePart]): IO[Session.PartStep[Unit]] =
    for {
      at <- atEntry(renderer, url, s.within(outer))
      step <- commitVars(
        renderer,
        s,
        at,
        // Every history value by the time the token comes: the page compares
        // them with the entry.
        answer = back.fold(Map.empty)(b =>
          VarKey.committedSignals(
            renderer.vars
              .committed(at.values)
              .view
              .filterKeys(renderer.vars.inHistory)
              .toMap
          ) ++ Option.when(outer.isEmpty)(
            PageWire.BackSignal -> Json.fromString(b)
          )
        )
      )
    } yield step

  /** `s` at a history entry's variables, `url`: [[fromHistory]]'s rule. */
  private def atEntry(
      renderer: Renderer,
      url: Map[VarKey, String],
      s: PagePart
  ): IO[PagePart] = {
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
    } yield s.copy(vars = entry ++ absent.filterNot((k, _) => shown(k)))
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

  /** Go from `s` to `chosen`, `s` at other values, already checked: those that
    * moved, and the `asked` ones, are changes to this session's own sources,
    * logged at the next number and sent as any change is ([[changed]]), with
    * the HA changes already waiting. Unpaced. Committed last even when no bytes
    * moved: the commit ends the pending ask (ADR 0025).
    */
  private def commitVars(
      renderer: Renderer,
      s: PagePart,
      chosen: PagePart,
      asked: Set[VarKey] = Set.empty,
      answer: Map[SignalId, Json] = Map.empty
  ): IO[Session.PartStep[Unit]] = {
    val moved = renderer.vars.moved(s.values, chosen.values)
    for {
      live <- site
        .liveFor(s.slug)
        .flatMap(
          _.liftTo[IO](LiveSite.notServed(s.slug))
        )
      at <- snapshots.snapshot(live, renderer)
      read <- changed(
        live,
        renderer,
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
        renderer.vars
          .committed(chosen.values)
          .view
          .filterKeys(asked ++ moved)
          .toMap,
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

  def warnAnomalies(renderer: Renderer, s: PagePart): IO[Unit] =
    renderer.anomalies(s).traverse_(w => logger.warn(w))
}

private[runtime] object SessionSteps {

  /** One step's frames of each part, outermost first, in the order they go: the
    * innermost's first, so a variable's commit, its declarer's, follows what it
    * moved in the parts inside (ADR 0025).
    */
  def commitsLast(parts: List[List[SseFrame]]): List[SseFrame] =
    parts.reverse.flatten

  /** What a painting is known by: a renderer's stamp, or the failure. */
  private def stampOf(installed: RendererState): AnyRef =
    installed.rendererOf.fold[AnyRef](installed)(_.generation)

  /** Where the `painted` innermost of a page's parts go: into the part around
    * them, or none where that is all of them.
    */
  private def holeOf(
      page: NonEmptyList[Renderer],
      painted: Int
  ): Option[NodeId] =
    page.toList.dropRight(painted).lastOption.flatMap(_.holeNode)

  /** One answer for a page's, its repaint if any part had one. */
  private def of(openings: NonEmptyList[Opening]): Opening =
    openings
      .collectFirst { case r: Opening.Repaint => r }
      .getOrElse(openings.last)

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
        step: Session.Step[Unit]
    ): Session.Step[Opened] =
      step.copy(answer =
        Opened(
          sent,
          step.frames.size,
          step.frames.map(_.bytes.size.toLong).sum
        )
      )
  }
}
