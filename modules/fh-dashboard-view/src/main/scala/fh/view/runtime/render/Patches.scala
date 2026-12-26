package fh.view.runtime.render

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.traverse.*
import cats.syntax.traverseFilter.*
import fh.view.runtime.decide.{Shared, SourceKey, Viewer, Viewing}
import fh.view.runtime.session.Reached
import fh.view.fetch.FetchSnapshot
import fh.view.model.{DomId, Ix, NodeId, Ready, SignalId, SlotRead, SlotValue}
import fh.view.model.DomId.selector
import io.circe.Json

import scala.collection.immutable.HashMap
import scala.jdk.CollectionConverters.*

/** One DOM patch, rendered to SSE only at the edge. A `Morph` carries its
  * target's id inside `html`; `Signals` touches no element (ADR 0017). Targets
  * are [[DomId]]s, never a [[NodeId]], with the `#` added here.
  *
  * A set's or a pick's host is changed by `Fill`, `Place` and `Leave`.
  */
private[runtime] enum Patch:
  case Morph(html: String)
  case Signals(values: Map[SignalId, Json])

  /** Everything inside `host`. */
  case Fill(host: DomId, html: String)

  /** One member before `target`, a member, or last in it, the host. */
  case Place(target: DomId, html: String, before: Boolean)

  /** `key` goes, by the id every clause of a member spells, since a caller
    * cannot say which one the client holds.
    */
  case Leave(key: NodeId)

  def toSse: SseFrame = this match
    case Patch.Morph(html)     => Datastar.patchElements(html)
    case Patch.Signals(values) => Datastar.patchSignals(values)
    // An empty `Inner` is not a well-formed patch.
    case Patch.Fill(target, "") =>
      Datastar.remove(s"${target.selector} > *")
    case Patch.Fill(target, html) =>
      Datastar.patch(html, PatchMode.Inner, Some(target.selector))
    case Patch.Place(target, html, before) =>
      Datastar.patch(
        html,
        if before then PatchMode.Before else PatchMode.Append,
        Some(target.selector)
      )
    case Patch.Leave(key) => Datastar.remove(DomId.derived(key).selector)

/** What a host's client does to show what was decided, in order; each key is
  * the [[Ix]] of a shown root.
  */
private[runtime] enum HostStep:
  case Fill
  case Leave(key: Ix)

  /** `None`: last. */
  case Place(key: Ix, before: Option[Ix])

/** A patch. No audience: the session that sends it produced it
  * ([[Patches.resume]]).
  *
  * `seeds` is, for a fill, the signals its bytes seed, a map per node: the
  * signal frame sends them, since a morph re-applies a seed only where its text
  * changed.
  */
private[runtime] case class Addressed(
    patch: Patch,
    seeds: List[Map[SignalId, SlotValue]] = Nil
)

/** The pure core of the live path, apart from [[Server]]'s `Ref`s and `IO`:
  * each session runs [[resume]] and [[encode]] for itself.
  */
private[runtime] object Patches {

  /** Loud, rather than caching `""` forever if `ownValues` and `renderPatch`
    * ever disagree on which nodes have a rendering.
    */
  private def mustRender(html: Option[String], id: NodeId): String =
    html.getOrElse(
      throw new IllegalStateException(
        s"'$id' has byte-slot values but no rendering"
      )
    )

  /** Everything a client is owed for `keys`, the source keys changed since its
    * position: a live pull, a variable's change and a reconnect alike (ADR
    * 0011).
    *
    * Candidates are what `keys` reach on this viewer's screen
    * ([[Renderer.owedBy]]), with what the session's owner logs of its own sets,
    * picks and gates as it works them out first ([[Renderer.deriveSession]]). A
    * signal is sent when a key names a read of its own, a node's HTML when one
    * names a read of its byte slots, compared with nothing; a slot under a
    * `valueWhile` is reached by the gate's key. A host whose pick or set key a
    * key names is filled; a member key is placed before its successor, or left,
    * back to front ([[MemberGraph.steps]]), as a page at `from` holds it.
    * Nothing inside a range sent whole or leaving is patched as well.
    *
    * `lost`: some of what was sent for `keys` never arrived, so a set's host is
    * filled rather than placed into: a place is not safe to repeat.
    */
  def resume(
      renderer: Renderer,
      cache: RenderCache,
      keys: List[SourceKey],
      shared: Shared,
      // The decisions' fetches, then this pull's reads; most ask none.
      decisions: Set[SlotRead] => IO[FetchSnapshot],
      answers: List[SlotRead] => IO[FetchSnapshot],
      viewer: Viewer,
      from: Reached,
      lost: Boolean = false
  ): IO[List[Addressed]] =
    renderer
      .decide(decisions) { run =>
        val at = shared.asking(run).viewing(viewer)
        val o = owing(renderer, keys, at, viewer, from, lost)
        (
          at,
          o,
          renderer.readsForPull(o.touched, o.filled, at, viewer.env)
        )
      }
      .flatMap { (at, o, reads) =>
        // Worked out in every round, so a gate whose fetch the first round
        // lacked is made in the next; done once the run has all it needs.
        viewer.dirty = Shared.Dirty.none
        answers(reads).flatMap(snapshot =>
          patches(renderer, cache, at, Viewing(snapshot), o)
        )
      }

  /** A host's steps, `host` as `shared` has it inside a member. */
  private final case class HostPlan(
      gid: NodeId,
      host: Ix,
      steps: List[HostStep]
  )

  /** What a resume owes one client, as `shared` decides it. */
  private final case class Owing(
      // The cards whose HTML a key reached.
      morphs: List[NodeId],
      plans: List[HostPlan],
      // From the candidates, not the patches: a signal-only change emits none.
      touched: List[NodeId],
      filled: List[NodeId],
      // Members placed this pull: their patch-form bytes carry no seed.
      placed: List[NodeId],
      // Which signal slots of each card a key reached; a placed node sends all.
      owed: Renderer.Owed
  )

  private def owing(
      renderer: Renderer,
      keys: List[SourceKey],
      shared: Shared,
      viewer: Viewer,
      from: Reached,
      lost: Boolean
  ): Owing = {
    val index = renderer.index
    val open = renderer.picks.chosen(shared)
    renderer.deriveSession(viewer, open, shared)
    val owed = renderer.owedBy(keys ++ viewer.logged, open, shared)
    val shown = (id: NodeId) => renderer.picks.visibleNode(id, open, shared)
    val candidates = owed.cards.keySet.asScala.iterator
      .filter(shown)
      .toList
      // Document order among siblings, since ids are location-derived.
      .sorted
    val hosts = owed.hosts.iterator
      .map(g => renderer.picks.hostOf(g) -> g)
      .filter((host, _) => shown(host))
      .toList
      .sorted
      .map(_._2)
    // A set's members, where no key fills its host.
    val placing =
      if (owed.members.isEmpty) Nil
      else
        owed.members.toList
          .filter((g, _) => !owed.hosts.contains(g) && shown(g))
          .sortBy(_._1)
    def fill(gid: NodeId) =
      HostPlan(
        gid,
        renderer.hostIx(gid, shared),
        List(HostStep.Fill)
      )
    val planned = hosts.map(fill) ++ placing.flatMap { (gid, ns) =>
      if (lost) Some(fill(gid))
      else
        renderer.members.setContainer(gid).flatMap { set =>
          val at =
            if (renderer.members.sessions(set)) from.own else from.store
          renderer.members.steps(set, ns, at, shared) match
            case Nil   => None
            case steps =>
              Some(HostPlan(gid, renderer.hostIx(gid, shared), steps))
        }
    }
    // A fill sends what is under its host, a place its key's subtree, and a
    // leave takes it away: every clause's, since the client may hold either.
    val whole: List[(Ix, Boolean)] = planned.flatMap(p =>
      p.steps.flatMap {
        case HostStep.Fill        => List(p.host -> false)
        case HostStep.Leave(k)    => index.ixsOf(index.id(k)).map(_ -> true)
        case HostStep.Place(k, _) => index.ixsOf(index.id(k)).map(_ -> true)
      }
    )
    def covered(ix: Ix): Boolean =
      whole.exists((root, itself) =>
        index.contains(root, ix) && (itself || root != ix)
      )
    val plans = planned.filterNot(p => covered(p.host))
    val reached = candidates.filterNot(
      renderer.nodeAt(_, shared).exists(n => covered(n.ix))
    )
    val placed = plans.flatMap(_.steps.collect { case HostStep.Place(k, _) =>
      index.id(k)
    })
    Owing(
      reached.filter(owed.cards.get(_).nn.html),
      plans,
      (reached ++ placed).distinct,
      plans.collect {
        case p if p.steps.exists {
              case HostStep.Fill => true; case _ => false
            } =>
          p.gid
      },
      placed,
      owed
    )
  }

  /** The batch's frame first, then the morphs, every leave, and each host's
    * fill or places: an anchor or a host is on the page when its patch runs.
    */
  private def patches(
      renderer: Renderer,
      cache: RenderCache,
      shared: Shared,
      viewing: Viewing,
      o: Owing
  ): IO[List[Addressed]] = {
    val index = renderer.index
    def structural(p: HostPlan): IO[List[Addressed]] =
      p.steps.flatTraverse {
        case HostStep.Fill =>
          IO {
            val content = renderer.renderHost(p.gid, shared, viewing)
            List(
              Addressed(
                Patch.Fill(renderer.hostId(p.gid), content.html),
                content.seeds
              )
            )
          }
        case HostStep.Place(key, before) =>
          placed(renderer, cache, index.id(key), shared, viewing).map(
            _.toList.map(html =>
              Addressed(
                Patch.Place(
                  before.fold(renderer.hostId(p.gid))(b =>
                    renderer.elementId(index.id(b))
                  ),
                  html,
                  before.isDefined
                )
              )
            )
          )
        case HostStep.Leave(_) => IO.pure(Nil)
      }
    val leaves = o.plans.flatMap(p =>
      p.steps.collect { case HostStep.Leave(k) =>
        Addressed(Patch.Leave(index.id(k)))
      }
    )
    for {
      morphs <- o.morphs.traverseFilter(
        morph(renderer, cache, shared, viewing, _)
      )
      placing <- o.plans.flatTraverse(structural)
    } yield {
      signalFrame(
        renderer,
        shared,
        viewing.fragments,
        o,
        placing.flatMap(_.seeds)
      ) ++ morphs ++ leaves ++ placing
    }
  }

  /** The batch's one signal frame (ADR 0017): each signal slot a key of the
    * pull reached, as computed now, plus the `fills`' seeds. Nothing is
    * compared with what the client has. A placed node sends all of its signals:
    * its patch-form bytes carry no seed. Seeds because a fill morphs onto what
    * the page has, and the morph re-applies a seed only where its text changed.
    * First, since the frame is a placed member's only value.
    */
  private def signalFrame(
      renderer: Renderer,
      shared: Shared,
      fragments: FetchSnapshot,
      o: Owing,
      fills: List[Map[SignalId, SlotValue]]
  ): List[Addressed] = {
    // Per session and per signal, so no tuple, `Some` or builder that a
    // lookup or a pair-taking `+=` would allocate: this was most of an extra
    // client's cost (`RenderBench.resumeSignalsFanout`). Never key a node's
    // signals by node id — that silently keeps one of the slider's four.
    val payload = HashMap.newBuilder[SignalId, Json]
    var any = false
    val placed = o.placed.toSet
    o.touched.foreach { id =>
      val all = placed.contains(id)
      val card = o.owed.cards.get(id)
      val slots = if (card == null) Nil else card.signals
      if (all || slots.nonEmpty)
        renderer.nodeAt(id, shared) match
          case Some(node) =>
            val now = renderer.signalsOf(id, node, shared, fragments)
            if (all)
              now.foreachEntry { (name, value) =>
                payload.addOne(name, SlotValue.json(value))
                any = true
              }
            else
              slots.foreach { slot =>
                val name = renderer.signalNameOf(id, node, shared, slot)
                if (name != null) {
                  val value = now.getOrElse(name.nn, null)
                  if (value != null) {
                    payload.addOne(name.nn, SlotValue.json(value.nn))
                    any = true
                  }
                }
              }
          case None => ()
    }
    fills.foreach(_.foreachEntry { (name, value) =>
      payload.addOne(name, SlotValue.json(value))
      any = true
    })
    if (!any) Nil
    else List(Addressed(Patch.Signals(payload.result())))
  }

  /** A node a key's slot in its HTML reached. A changed input can render the
    * same bytes (a rounded reading), and they are sent: a morph to what the
    * page has changes nothing in its DOM.
    */
  private[runtime] def morph(
      renderer: Renderer,
      cache: RenderCache,
      shared: Shared,
      viewing: Viewing,
      id: NodeId
  ): IO[Option[Addressed]] =
    IO(
      renderer
        .ownValues(id, shared, viewing.fragments)
        .map(own =>
          Addressed(Patch.Morph(cached(renderer, cache, id, own, shared)))
        )
    )

  /** Through the slug's [[RenderCache]], so the sessions one tick wakes share a
    * node's render. Runs inside its caller's `IO`.
    */
  private def cached(
      renderer: Renderer,
      cache: RenderCache,
      id: NodeId,
      own: Own,
      shared: Shared
  ): String =
    cache(own.ix, renderer, own.values)(
      mustRender(renderer.renderPatch(id, shared, own.values), id)
    )

  /** What a placed member inserts. One that is a leaf comes through the cache
    * as any target does; one holding nodes renders per viewer, since it can
    * show this viewer's choice.
    */
  private def placed(
      renderer: Renderer,
      cache: RenderCache,
      id: NodeId,
      shared: Shared,
      viewing: Viewing
  ): IO[Option[String]] =
    IO(
      if (renderer.memberIsTarget(id))
        renderer
          .ownValues(id, shared, viewing.fragments)
          .map(cached(renderer, cache, id, _, shared))
      else
        renderer.renderMemberTraced(id, shared, viewing).map(_.html)
    )

  /** A part of the page as it is to be painted. */
  private[runtime] final case class Painting(
      renderer: Renderer,
      shared: Shared,
      viewing: Viewing
  )

  /** The outermost of `parts` with the rest in it, as a page load paints them:
    * one morph. In `hole`, the node it stands in, where one is: an edit that
    * gives an island its first `c.islands` moves its root's id.
    */
  private[runtime] def repaint(
      parts: NonEmptyList[Painting],
      hole: Option[NodeId]
  ): List[SseFrame] =
    painted(parts.toList)(paint =>
      hole.fold(
        Datastar.patchWritten(s"#${parts.head.renderer.rootId}")(paint)
      )(at =>
        Datastar.patchWritten(s"#${Renderer.holeId(at)}")(
          Renderer.inHole(at, _)(paint)
        )
      )
    )

  /** What another page shows that this one does not, with `head`: the head
    * elements that changed ([[PageShell.Head]]) and the variable shell
    * ([[Navigated.landedShell]]). Replaced, not morphed, since node ids are per
    * island and a morph would hand one island's focus, input value or scroll to
    * the other's node of that id. In `hole`, the node they stand in, where the
    * page keeps the parts around them; without one by the outermost root's id,
    * which both pages have ([[Server.swap]]).
    */
  private[runtime] def landing(
      parts: List[Painting],
      hole: Option[NodeId],
      head: String
  ): List[SseFrame] =
    painted(parts)(paint =>
      Datastar.landingWritten(head)(out =>
        hole.fold(paint(out))(Renderer.inHole(_, out)(paint))
      )
    )

  private def painted(parts: List[Painting])(
      patch: (Sink => List[Map[SignalId, SlotValue]]) => (
          SseFrame,
          List[Map[SignalId, SlotValue]]
      )
  ): List[SseFrame] = {
    val (morph, seeds) = patch(paintInto(parts, _))
    // The seeds alone are not enough: the morph re-applies a seed only when
    // its text changed, so on a page that missed frames (a forgotten session,
    // a restart) a value that moved and came back stayed where the frames
    // left it.
    val values =
      seeds.iterator.flatten.map((name, v) => name -> SlotValue.json(v)).toMap
    morph :: Option.when(values.nonEmpty)(Patch.Signals(values).toSse).toList
  }

  private def paintInto(
      parts: List[Painting],
      out: Sink
  ): List[Map[SignalId, SlotValue]] = parts match
    case Nil                                         => Nil
    case Painting(renderer, shared, viewing) :: rest =>
      var within = List.empty[Map[SignalId, SlotValue]]
      val own = renderer.renderBodyInto(
        out,
        shared,
        viewing,
        sink => within = paintInto(rest, sink)
      )
      own.seeds ++ within

  /** Merges adjacent morphs and adjacent signal frames, never across an insert
    * or remove: a later morph may target what the insert created.
    */
  def encode(patches: List[Addressed]): List[SseFrame] =
    patches
      .map(_.patch)
      // A run of morphs, newest first, is written as one event unjoined.
      .foldLeft(List.empty[Either[List[String], Patch]]) {
        case (Left(morphs) :: rest, Patch.Morph(next)) =>
          Left(next :: morphs) :: rest
        case (acc, Patch.Morph(html)) => Left(List(html)) :: acc
        // Adjacent only, which keeps the trailing cursor an ack: past an
        // element patch it stays its own event (ADR 0011).
        case (Right(Patch.Signals(before)) :: rest, Patch.Signals(next)) =>
          Right(Patch.Signals(before ++ next)) :: rest
        case (acc, one) => Right(one) :: acc
      }
      .reverse
      .map {
        case Left(morphs) => Datastar.patchElements(morphs.reverse)
        case Right(one)   => one.toSse
      }

}
