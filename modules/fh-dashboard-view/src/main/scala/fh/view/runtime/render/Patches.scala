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
import scala.util.control.NonFatal

/** One DOM patch of a [[Send]], rendered to SSE only at the edge. A `Morph`
  * carries its target's id inside `html`. Targets are [[DomId]]s, never a
  * [[NodeId]], with the `#` added here.
  *
  * A set's or a pick's host is changed by `Fill`, `Place` and `Leave`.
  */
private[runtime] enum Patch:
  case Morph(html: String)

  /** Everything inside `host`. */
  case Fill(host: DomId, html: String)

  /** One member before `target`, a member, or last in it, the host. */
  case Place(target: DomId, html: String, before: Boolean)

  /** `key` goes, by the id every clause of a member spells, since a caller
    * cannot say which one the client holds.
    */
  case Leave(key: NodeId)

  /** Encoded as it was rendered: what is too large to hold as a `String`. */
  case Written(frame: SseFrame)

  def toSse: SseFrame = this match
    case Patch.Morph(html)    => Datastar.patchElements(html)
    case Patch.Written(frame) => frame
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

/** The pure core of the live path, apart from [[Server]]'s `Ref`s and `IO`:
  * each session runs [[resume]] for itself.
  */
private[runtime] object Patches {

  /** What some HTML reads, a map per node. */
  private type Seeds = List[Map[SignalId, SlotValue]]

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
      keys: List[SourceKey],
      shared: Shared,
      // The decisions' fetches, then this pull's reads; most ask none.
      decisions: Set[SlotRead] => IO[FetchSnapshot],
      answers: List[SlotRead] => IO[FetchSnapshot],
      viewer: Viewer,
      from: Reached,
      lost: Boolean = false
  ): IO[Send] =
    renderer
      .decide(decisions) { run =>
        val at = shared.asking(run).viewing(viewer)
        val o = owing(renderer, keys, at, viewer, from, lost)
        (
          at,
          o,
          if (o.again.isEmpty)
            renderer.readsForPull(o.touched, o.filled, at, viewer.env)
          // What is in one of them is asked as a page asks it.
          else renderer.fetchesForPage(at, viewer.env)
        )
      }
      .flatMap { (at, o, reads) =>
        // Worked out in every round, so a gate whose fetch the first round
        // lacked is made in the next; done once the run has all it needs.
        viewer.dirty = Shared.Dirty.none
        answers(reads)
          .flatMap(snapshot => patches(renderer, at, Viewing(snapshot), o))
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
      owed: Renderer.Owed,
      // Those a page may show as failed ([[Renderer.failed]]), sent whole.
      again: List[NodeId]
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
    val moved: List[(Ix, Boolean)] = planned.flatMap(p =>
      p.steps.flatMap {
        case HostStep.Fill        => List(p.host -> false)
        case HostStep.Leave(k)    => index.ixsOf(index.id(k)).map(_ -> true)
        case HostStep.Place(k, _) => index.ixsOf(index.id(k)).map(_ -> true)
      }
    )
    def within(ranges: List[(Ix, Boolean)], ix: Ix): Boolean =
      ranges.exists((root, itself) =>
        index.contains(root, ix) && (itself || root != ix)
      )
    // One a key reached, itself or inside: what is inside is not on a page that
    // shows it as failed.
    val again =
      if (renderer.failed.isEmpty) Nil
      else {
        val reached = planned.map(_.host) ++
          candidates.flatMap(renderer.nodeAt(_, shared)).map(_.ix)
        renderer.failed.keys.toList.sorted
          .flatMap(id => renderer.nodeAt(id, shared).map(id -> _.ix))
          .filter((_, ix) => reached.exists(index.contains(ix, _)))
          .filterNot((_, ix) => within(moved, ix))
      }
    val whole = moved ++ again.map(_._2 -> true)
    def covered(ix: Ix): Boolean = within(whole, ix)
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
      owed,
      // The outermost: what is in one is sent with it.
      again
        .filterNot((_, ix) => within(again.map(_._2 -> false), ix))
        .map(_._1)
    )
  }

  /** The morphs, then every leave, then each host's fill or places: an anchor
    * or a host is on the page when its patch runs.
    */
  private def patches(
      renderer: Renderer,
      shared: Shared,
      viewing: Viewing,
      o: Owing
  ): IO[Send] = {
    val index = renderer.index
    def structural(p: HostPlan): IO[List[(Patch, Seeds)]] =
      p.steps.flatTraverse {
        case HostStep.Fill =>
          IO {
            val content = renderer.renderHost(p.gid, shared, viewing)
            List(
              Patch.Fill(renderer.hostId(p.gid), content.html) -> content.seeds
            )
          }
        case HostStep.Place(key, before) =>
          placed(renderer, index.id(key), shared, viewing).map(
            _.toList.map((html, seeds) =>
              Patch.Place(
                before.fold(renderer.hostId(p.gid))(b =>
                  renderer.elementId(index.id(b))
                ),
                html,
                before.isDefined
              ) -> seeds
            )
          )
        case HostStep.Leave(_) => IO.pure(Nil)
      }
    for {
      signals <- IO(signalsOwed(renderer, shared, viewing.fragments, o))
      (values, failed) = signals
      // Its error is all that is sent of a card: what is in it has no place on
      // a page the send reaches a second time.
      kept = if (failed.isEmpty) o else outside(failed.map(_._1), o, renderer)
      morphs <- kept.morphs.traverseFilter(
        morph(renderer, shared, viewing, _)
      )
      placing <- kept.plans.flatTraverse(structural)
      again <- kept.again.flatTraverse(id =>
        IO(renderer.renderWhole(id, shared, viewing).toList)
      )
    } yield {
      val leaves = kept.plans.flatMap(p =>
        p.steps.collect { case HostStep.Leave(k) =>
          Patch.Leave(index.id(k))
        }
      )
      Send(
        withSeeds(values, placing.flatMap(_._2) ::: again.flatMap(_.seeds)),
        morphs ::: again.map(t => Patch.Morph(t.html)) ::: leaves :::
          placing.map(_._1) ::: failed.collect {
            case (ix, error)
                if !failed.exists((o, _) => o != ix && index.contains(o, ix)) =>
              error
          }
      )
    }
  }

  /** `o` without what is in one of `failed`. */
  private def outside(failed: List[Ix], o: Owing, renderer: Renderer): Owing = {
    val index = renderer.index
    def kept(ix: Ix): Boolean = !failed.exists(index.contains(_, ix))
    def keptNode(id: NodeId): Boolean = index.ixsOf(id).forall(kept)
    o.copy(
      morphs = o.morphs.filter(keptNode),
      plans = o.plans.filter(p => kept(p.host)),
      again = o.again.filter(keptNode)
    )
  }

  /** The values of the send (ADR 0017): each signal slot a key of the pull
    * reached, as computed now. Nothing is compared with what the client has.
    * And each card whose values raised, as failed.
    */
  private def signalsOwed(
      renderer: Renderer,
      shared: Shared,
      fragments: FetchSnapshot,
      o: Owing
  ): (HashMap[SignalId, Json], List[(Ix, Patch)]) = {
    // Per session and per signal, so no tuple, `Some` or builder that a
    // lookup or a pair-taking `+=` would allocate: this was most of an extra
    // client's cost (`RenderBench.resumeSignalsFanout`). Never key a node's
    // signals by node id — that silently keeps one of the slider's four.
    val payload = HashMap.newBuilder[SignalId, Json]
    var failed: List[(Ix, Patch)] = Nil
    val placed = o.placed.toSet
    o.touched.foreach { id =>
      val all = placed.contains(id)
      val card = o.owed.cards.get(id)
      val slots = if (card == null) Nil else card.signals
      if (all || slots.nonEmpty)
        renderer.nodeAt(id, shared) match
          case Some(node) =>
            val now =
              try renderer.signalsOf(id, node, shared, fragments)
              catch {
                case NonFatal(e) =>
                  failed ::=
                    node.ix -> Patch.Morph(renderer.cannotShow(node, e))
                  Map.empty
              }
            if (all)
              now.foreachEntry { (name, value) =>
                payload.addOne(name, SlotValue.json(value))
              }
            else
              slots.foreach { slot =>
                val name = renderer.signalNameOf(id, node, shared, slot)
                if (name != null) {
                  val value = now.getOrElse(name.nn, null)
                  if (value != null) {
                    payload.addOne(name.nn, SlotValue.json(value.nn))
                  }
                }
              }
          case None => ()
    }
    payload.result() -> failed
  }

  /** And what the HTML of the send reads, which has none of it in its bytes. */
  private def withSeeds(
      values: HashMap[SignalId, Json],
      seeds: Seeds
  ): Map[SignalId, Json] =
    if (seeds.isEmpty) values
    else {
      val all = HashMap.newBuilder[SignalId, Json]
      all ++= values
      seeds.foreach(_.foreachEntry { (name, value) =>
        all.addOne(name, SlotValue.json(value))
      })
      all.result()
    }

  /** A node a key's slot in its HTML reached. A changed input can render the
    * same bytes (a rounded reading), and they are sent: a morph to what the
    * page has changes nothing in its DOM.
    */
  private[runtime] def morph(
      renderer: Renderer,
      shared: Shared,
      viewing: Viewing,
      id: NodeId
  ): IO[Option[Patch.Morph]] =
    IO[Option[Patch.Morph]](
      renderer
        .renderPatch(id, shared, viewing)
        .map(Patch.Morph(_))
    ).handleError(e =>
      renderer
        .nodeAt(id, shared)
        .map(node => Patch.Morph(renderer.cannotShow(node, e)))
    )

  /** What a placed member inserts. One that is a leaf is its own patch; one
    * holding nodes is walked, and answers what its nodes read.
    */
  private def placed(
      renderer: Renderer,
      id: NodeId,
      shared: Shared,
      viewing: Viewing
  ): IO[Option[(String, Seeds)]] =
    if (renderer.memberIsTarget(id))
      morph(renderer, shared, viewing, id).map(_.map(_.html -> Nil))
    else
      IO(
        renderer
          .renderMemberTraced(id, shared, viewing)
          .map(t => t.html -> t.seeds)
      )

  /** A part of the page as it is to be painted. */
  private[runtime] final case class Painting(
      renderer: Renderer,
      shared: Shared,
      viewing: Viewing
  )

  /** The outermost of `parts` with the rest in it: one morph. In `hole`, the
    * node it stands in, where one is: an edit that gives an island its first
    * `c.islands` moves its root's id.
    */
  private[runtime] def repaint(
      parts: NonEmptyList[Painting],
      hole: Option[NodeId]
  ): Send =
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
    * elements that changed ([[PageShell.Head]]). Replaced, not morphed, which
    * would hand one island's focus, input value or scroll to what stands in its
    * place. In `hole`, the node they stand in, where the page keeps the parts
    * around them; without one by the outermost root's id, which both pages have
    * ([[Server.swap]]).
    */
  private[runtime] def landing(
      parts: List[Painting],
      hole: Option[NodeId],
      head: String
  ): Send =
    if (parts.isEmpty && hole.isEmpty && head.isEmpty) Send.empty
    else
      painted(parts)(paint =>
        Datastar.landingWritten(head)(out =>
          hole.fold(paint(out))(Renderer.inHole(_, out)(paint))
        )
      )

  private def painted(parts: List[Painting])(
      patch: (Sink => Seeds) => (SseFrame, Seeds)
  ): Send = {
    val (morph, seeds) = patch(paintInto(parts, _))
    Send(
      seeds.iterator.flatten.map((name, v) => name -> SlotValue.json(v)).toMap,
      List(Patch.Written(morph))
    )
  }

  private def paintInto(
      parts: List[Painting],
      out: Sink
  ): Seeds = parts match
    case Nil                                         => Nil
    case Painting(renderer, shared, viewing) :: rest =>
      var within: Seeds = Nil
      val own = renderer.renderBodyInto(
        out,
        shared,
        viewing,
        sink => within = paintInto(rest, sink),
        SlotForm.Patch
      )
      own.seeds ++ within
}
