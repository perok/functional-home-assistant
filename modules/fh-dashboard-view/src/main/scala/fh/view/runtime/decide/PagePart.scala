package fh.view.runtime.decide

import api.homeassistant.ws.domain.HaUser
import cats.Traverse
import cats.data.StateT
import cats.effect.IO
import cats.syntax.all.*
import fh.view.fetch.Providers
import fh.view.model.{Access, Dashboard, PagePath}

/** What one client's session knows of one dashboard its page shows. '''The one
  * rule for a per-client record''': written only where bytes are sent to this
  * client, never from what another client or a shared structure believes.
  *
  *   - `slug`: that island. A navigation starts new parts, but for the ones
  *     both pages are in ([[SessionState.goingTo]]).
  *   - `place`: where it is in [[SessionState.parts]], which names its numbers
  *     in the cursor. A part keeps its place for its life.
  *   - `vars`: the viewer's node-variable choices, here because a pull has no
  *     request to read them off (issue #209). Every case the viewer is shown
  *     follows from them and the state ([[PickGraph.chosen]]), so only
  *     `VarKey`s cross a renderer swap, which [[Renderer.recheck]] checks.
  *   - `initialValues`: where the document opened a variable that has an
  *     initial transform, decided once from the state it was rendered on. Not a
  *     choice: no `v.` param, and a reconnect does not carry it.
  *   - `around`: what the parts around it hold ([[PagePart.within]]), whose
  *     variables its cards read as they do its own.
  *   - `position`, `sent`: the last store number this session processed, and
  *     the last [[Reached]] it put on its wire, the most its client can echo.
  *     They differ when a processed change sent nothing.
  *   - `own`, `log`: its own events' counter (a choice, a repaint, HA going
  *     away, the opening of a session the server forgot), and its sources'
  *     changes, its variables', at those numbers. Its own events are processed
  *     as they happen, so `own` is also how far it has processed its own log.
  *   - `checkedBy`: the [[Renderer.generation]] `vars` and `initialValues` were
  *     last checked against ([[Renderer.recheck]]).
  *   - `painter`: what this DOM was painted under, and at which number
  *     ([[Painter]]).
  *   - `path`: the page's, the same on each of its parts: what their cards read
  *     as `page_path` ([[Dashboard.PathKey]]).
  *   - `viewer`: who looks, on each part as well ([[Dashboard.ViewerKey]],
  *     [[SessionSteps.seenBy]]).
  *   - `fetches`: what answers it, on each part as well, where that is more
  *     than what is shared ([[Snapshots.answerFor]]).
  *   - `decisions`: the decisions of the session's scope, those reading its
  *     variables, as its last step left them ([[Renderer.viewer]]).
  */
final case class PagePart(
    slug: String,
    path: PagePath,
    viewer: Option[HaUser],
    place: Int,
    vars: Map[VarKey, String],
    position: Long,
    sent: Reached,
    own: Long = 0L,
    initialValues: Map[VarKey, String] = Map.empty,
    checkedBy: Option[AnyRef] = None,
    painter: Painter = Painter.Unpainted,
    log: SourceLog = SourceLog.empty,
    decisions: SessionDecisions = SessionDecisions.none,
    around: Map[VarKey, String] = Map.empty,
    private[runtime] val fetches: Option[Providers] = None
) {

  /** A repaint of everything from the store's snapshot `store`, an own event:
    * at a number the page already has, a lost repaint would look applied.
    */
  private[runtime] def painted(
      by: Stamp,
      store: Long
  ): PagePart = {
    val next = ownEvent(Nil)
    val at = Reached(store, next.own)
    next.copy(
      position = store,
      sent = at,
      painter = Painter.By(by, at)
    )
  }

  /** What `v`, a step of this session's owner, leaves: its decisions, and what
    * it found changed logged at the next own number.
    */
  private[runtime] def decided(v: Viewer): PagePart = {
    val next = if (v.logged.isEmpty) this else ownEvent(v.logged)
    next.copy(decisions = v.result)
  }

  /** All it has processed is on its wire: what it sends now carries the number.
    */
  private[runtime] def told: PagePart = copy(sent = processed)

  /** The variables that moved after `own`, a number its page echoes. */
  private[runtime] def movedSince(own: Long): Set[VarKey] =
    log.since(own + 1).collect { case SourceKey.Var(key) => key }.toSet

  /** The next own number, `keys` logged at it. */
  private[runtime] def ownEvent(keys: List[SourceKey]): PagePart = {
    val k = own + 1
    copy(own = k, log = log.written(keys, k))
  }

  private[runtime] def paintedBy(renderer: Stamp): Boolean =
    painter match
      case Painter.By(p, _) => p eq renderer
      case _                => false

  /** How far this session has processed both logs. */
  private[runtime] def processed: Reached = Reached(position, own)

  /** What this viewer is shown: a choice, else the start; [[VarGraph]] fills
    * the declared value under both. Over all of it, what the parts around it
    * hold and what no viewer chooses.
    */
  def values: Map[VarKey, String] =
    (initialValues ++ vars ++ around)
      .updated(Dashboard.PathKey, path.text)
      .updated(Dashboard.ViewerKey, Access.viewer(viewer))

  /** As it is with `outer` around it, none for the outermost or where that has
    * not changed: a value is held by the part declaring it alone, so no two can
    * disagree.
    */
  private[runtime] def within(outer: Option[PagePart]): PagePart =
    outer.fold(this)(o => copy(around = o.values))
}

object PagePart {

  /** `f` on each of `parts`, outermost first, given what it left of the one
    * before ([[PagePart.within]]).
    */
  private[runtime] def inward[G[_]: Traverse, A, B](parts: G[(A, PagePart)])(
      f: (A, PagePart, Option[PagePart]) => IO[(PagePart, B)]
  ): IO[G[(PagePart, B)]] =
    parts
      .traverse((on, part) =>
        StateT((outer: Option[PagePart]) =>
          f(on, part, outer).map(done => Some(done._1) -> done)
        )
      )
      .runA(None)

  /** `slug` alone on a page of its own name, for anyone. */
  def on(slug: String): PagePart =
    at(slug, PagePath(List(slug)), None, 0)

  def at(
      slug: String,
      path: PagePath,
      viewer: Option[HaUser],
      place: Int
  ): PagePart =
    PagePart(slug, path, viewer, place, Map.empty, 0L, Reached(0L, 0L))
}

/** What a session's DOM was painted under. A step under any other installed
  * renderer answers as a swap does, a repaint or a reload, and never diffs: an
  * `Ix` is one renderer's ([[SessionSteps.swapAnswer]]).
  */
enum Painter {

  /** Nothing yet. */
  case Unpainted

  /** `at`: the painting's numbers, the oldest a reconnect may echo; one behind
    * it describes a DOM the painting replaced.
    */
  case By(stamp: Stamp, at: Reached)

  /** Told to reload while `installed` was (a renderer's stamp or a failure);
    * nothing more is sent until that changes.
    */
  case Reloading(installed: AnyRef)
}

/** What painted a session's page, compared by reference ([[Painter]]). It keeps
  * what a swap's answer reads of the renderer it replaces: whether the head
  * moved.
  */
private[runtime] final class Stamp(val reloadHash: String)

/** Where a page stands: every shared change up to `store`, numbered by the
  * store, and every one of its session's own up to `own`, numbered by the
  * session (ADR 0011). Each grows on its own, so two are compared field by
  * field.
  */
final case class Reached(store: Long, own: Long) derives CanEqual {

  /** Short of `o` in either numbering. */
  def behind(o: Reached): Boolean = store < o.store || own < o.own
}
