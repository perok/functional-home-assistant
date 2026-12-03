package fh.view.runtime

import cats.effect.IO
import cats.syntax.traverse.*
import cats.syntax.traverseFilter.*
import fh.view.fetch.FetchSnapshot
import fh.view.model.{
  DomId,
  EntityRead,
  Ix,
  NodeId,
  Part,
  SignalId,
  SlotRead,
  SlotValue,
  TreeIndex
}
import fh.view.model.DomId.selector
import io.circe.Json

import scala.collection.immutable.{BitSet, HashMap}

/** One DOM patch, rendered to SSE only at the edge. A `Morph` carries its
  * target's id inside `html`; `Signals` touches no element (ADR 0017). Targets
  * are [[DomId]]s, never a [[NodeId]], with the `#` added here.
  *
  * A set's or a pick's host is changed by `Fill`, `Place` and `Leave`, which
  * name the host's [[Ix]] and what it then shows ([[Patches.applied]] reads
  * them).
  */
private[runtime] enum Patch:
  case Morph(html: String)
  case Signals(values: Map[SignalId, Json])

  /** Everything inside `host`, whose element is `target`; `shows` is the root
    * of each thing now in it.
    */
  case Fill(
      host: Ix,
      target: DomId,
      html: String,
      shows: Option[IArray[Ix]]
  )

  /** One member into `host`, which then shows `shown`: before `before`, or
    * last. `target` is `before`'s element, else the host's.
    */
  case Place(
      host: Ix,
      target: DomId,
      html: String,
      shown: Ix,
      before: Option[Ix]
  )

  /** `key`, in `host`, goes: by id, as every clause of a member spells it,
    * since a caller cannot say which one the client holds.
    */
  case Leave(host: Ix, key: NodeId)

  def toSse: SseFrame = this match
    case Patch.Morph(html)     => Datastar.patchElements(html)
    case Patch.Signals(values) => Datastar.patchSignals(values)
    // An empty `Inner` is not a well-formed patch.
    case Patch.Fill(_, target, "", _) =>
      Datastar.remove(s"${target.selector} > *")
    case Patch.Fill(_, target, html, _) =>
      Datastar.patch(html, PatchMode.Inner, Some(target.selector))
    case Patch.Place(_, target, html, _, before) =>
      Datastar.patch(
        html,
        if before.isDefined then PatchMode.Before else PatchMode.Append,
        Some(target.selector)
      )
    case Patch.Leave(_, key) => Datastar.remove(DomId.derived(key).selector)

/** What a host's client does to show what was decided, in order
  * ([[Patches.planHost]]); each key is the [[Ix]] of a shown root. `Fill` with
  * no keys empties the host.
  */
private[runtime] enum HostStep:
  case Fill(keys: IArray[Ix])
  case Leave(key: Ix)

  /** `None`: last. */
  case Place(key: Ix, before: Option[Ix])

/** A patch and what it does to its client's record. No audience: the session
  * that sends it produced it ([[Patches.resume]]).
  *
  * `establishes` is what its bytes put in the DOM, so that after applying any
  * patch, `holds` describes it.
  *
  * `seeds` is, for a fill, the signals its bytes seed: the signal frame sends
  * them, since a morph re-applies a seed only where its text changed.
  */
private[runtime] case class Addressed(
    patch: Patch,
    establishes: Map[Ix, Held] = Map.empty,
    seeds: Map[SignalId, SlotValue] = Map.empty
)

/** The pure core of the live path, apart from [[Server]]'s `Ref`s and `IO`:
  * each session runs [[resume]], [[applied]] and [[encode]] for itself.
  */
private[runtime] object Patches {

  /** Loud, rather than caching `""` forever if `byteSlotValues` and
    * `renderPatch` ever disagree on which nodes have a rendering.
    */
  private def mustRender(html: Option[String], id: NodeId): String =
    html.getOrElse(
      throw new IllegalStateException(
        s"'$id' has byte-slot values but no rendering"
      )
    )

  /** The indices of a longest increasing run of `positions`, the survivors that
    * need no move. A set ordered on a live value reorders on every crossing,
    * and moving everything is a patch storm. O(n²) on purpose: n is a room's
    * lights, and this version is checkable.
    */
  private def longestRun(positions: Array[Int]): Set[Int] = {
    val n = positions.length
    if (n == 0) Set.empty
    else {
      // len(i): longest increasing run ending at i. prev(i): its predecessor.
      val len = Array.fill(n)(1)
      val prev = Array.fill(n)(-1)
      // Loops, not a guarded `for`: its closure per step was over a third of
      // a reorder's plan (RenderBench.publishSetOrderedFanout).
      var i = 1
      while (i < n) {
        var j = 0
        while (j < i) {
          if (positions(j) < positions(i) && len(j) + 1 > len(i)) {
            len(i) = len(j) + 1
            prev(i) = j
          }
          j += 1
        }
        i += 1
      }
      Iterator
        .iterate((0 until n).maxBy(len))(prev(_))
        .takeWhile(_ >= 0)
        .toSet
    }
  }

  /** The steps that turn a host whose client shows `held` into one showing
    * `decided`. `None` is a page nobody knows, where only a fill is safe. A
    * kept key is held, decided and not `again`; the rest of `held` leaves, so a
    * key sent `again` is taken out and put back whole, and the placing runs
    * back to front so each anchor is on the page when its turn comes.
    */
  private[runtime] def planHost(
      held: Option[IArray[Ix]],
      decided: IArray[Ix],
      again: Ix => Boolean
  ): List[HostStep] = held match
    case None                         => List(HostStep.Fill(decided))
    case Some(was) if decided.isEmpty => was.toList.map(HostStep.Leave(_))
    // Most hosts on a pull, where the search below builds its maps to say so.
    case Some(was) if was.sameElements(decided) && !decided.exists(again) =>
      Nil
    case Some(was) =>
      val heldAt = was.indices.map(i => was(i) -> i).toMap
      val keepable = decided.toList.filter(k => heldAt.contains(k) && !again(k))
      if keepable.isEmpty then List(HostStep.Fill(decided))
      else {
        val run = longestRun(keepable.map(heldAt).toArray)
        val stays = keepable.zipWithIndex.collect {
          case (k, i) if run(i) => k
        }.toSet
        val leaves = was.toList.filterNot(stays).map(HostStep.Leave(_))
        val places = decided.indices.reverseIterator.collect {
          case i if !stays(decided(i)) =>
            HostStep.Place(
              decided(i),
              Option.when(i + 1 < decided.length)(decided(i + 1))
            )
        }
        leaves ++ places
      }

  /** Everything a client is owed for `keys`, the source keys changed since its
    * position, and for the `forgotten` places a reconnect's echoed send dropped
    * ([[Held.upTo]]). One call for a live pull and a reconnect (ADR 0011).
    *
    * Candidates are what `keys` reach on this viewer's screen
    * ([[Renderer.owedBy]]) and each forgotten place. A node is sent when its
    * byte-slot values differ from what this viewer holds. A host's keys are
    * decided now and planned against the list it holds ([[planHost]]); a
    * forgotten key with no rendering of its own is sent whole again. Nothing
    * inside a range sent whole or leaving is patched as well.
    */
  def resume(
      renderer: Renderer,
      cache: RenderCache,
      keys: List[SourceKey],
      forgotten: BitSet,
      holds: Map[Ix, Held],
      shared: Shared,
      // The decisions' fetches, then this pull's reads; most ask none.
      decisions: Set[SlotRead] => IO[FetchSnapshot],
      answers: List[SlotRead] => IO[FetchSnapshot],
      env: VarEnv
  ): IO[List[Addressed]] =
    renderer
      .decide(decisions) { run =>
        val at = shared.asking(run).viewing(env)
        val o = owing(renderer, keys, forgotten, holds, at)
        (
          at,
          o,
          renderer.readsForPull(o.touched, o.filled, at, env)
        )
      }
      .flatMap { (at, o, reads) =>
        answers(reads).flatMap(snapshot =>
          patches(renderer, cache, holds, at, Viewing(snapshot), o)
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
      morphs: List[NodeId],
      plans: List[HostPlan],
      // From the candidates, not the patches: a signal-only change emits none.
      touched: List[NodeId],
      filled: List[NodeId],
      // Members placed this pull: their patch-form bytes carry no seed.
      placed: List[NodeId],
      // What the pull was woken by, and what a reconnect dropped: a signal is
      // sent when a key names a read of its own, and all of a forgotten or
      // placed node's are.
      keys: List[SourceKey] = Nil,
      forgotten: BitSet = BitSet.empty
  )

  private def owing(
      renderer: Renderer,
      keys: List[SourceKey],
      forgotten: BitSet,
      holds: Map[Ix, Held],
      shared: Shared
  ): Owing = {
    val index = renderer.index
    val open = renderer.picks.chosen(shared)
    // A forgotten place of another clause is not what this viewer is shown;
    // an id with one place needs no decision.
    val owed = renderer.owedBy(keys, open, shared)
    if (forgotten.nonEmpty)
      owed ++= forgotten.iterator
        .filter { i =>
          val id = index.id(Ix(i))
          index.ixsOf(id).sizeIs == 1 ||
          renderer.ixAt(id, shared).exists(_.toInt == i)
        }
        .map(i => index.id(Ix(i)))
    val candidates = owed.iterator.distinct
      .filter(renderer.picks.visibleNode(_, open, shared))
      .toList
      // Document order among siblings, since ids are location-derived.
      .sorted
    owe(
      renderer,
      holds,
      shared,
      candidates,
      candidates.flatMap(renderer.hostsAt(_, shared)).distinct,
      k => forgotten(k.toInt) && !renderer.hasOwnRendering(k)
    ).copy(keys = keys, forgotten = forgotten)
  }

  private def owe(
      renderer: Renderer,
      holds: Map[Ix, Held],
      shared: Shared,
      candidates: List[NodeId],
      hosts: List[NodeId],
      again: Ix => Boolean
  ): Owing = {
    val index = renderer.index
    val planned = hosts
      .flatMap { gid =>
        val host = renderer.hostIx(gid, shared)
        planHost(
          holds.get(host).flatMap(_.shows),
          renderer.decidedKeys(gid, shared),
          again
        ) match
          case Nil   => None
          case steps => Some(HostPlan(gid, host, steps))
      }
    // A fill sends what is under its host, a place its key's subtree, and a
    // leave takes it away: every clause's, since the client may hold either.
    val whole: List[(Ix, Boolean)] = planned.flatMap(p =>
      p.steps.flatMap {
        case HostStep.Fill(_)     => List(p.host -> false)
        case HostStep.Leave(k)    => index.ixsOf(index.id(k)).map(_ -> true)
        case HostStep.Place(k, _) => index.ixsOf(index.id(k)).map(_ -> true)
      }
    )
    def covered(ix: Ix): Boolean =
      whole.exists((root, itself) =>
        index.contains(root, ix) && (itself || root != ix)
      )
    val plans = planned.filterNot(p => covered(p.host))
    val morphs = candidates.filterNot(
      renderer.nodeAt(_, shared).exists(n => covered(n.ix))
    )
    val placed = plans.flatMap(_.steps.collect { case HostStep.Place(k, _) =>
      index.id(k)
    })
    Owing(
      morphs,
      plans,
      (morphs ++ placed).distinct,
      plans.collect {
        case p if p.steps.exists {
              case HostStep.Fill(_) => true; case _ => false
            } =>
          p.gid
      },
      placed
    )
  }

  /** The batch's frame first, then the morphs, every leave, and each host's
    * fill or places: an anchor or a host is on the page when its patch runs.
    */
  private def patches(
      renderer: Renderer,
      cache: RenderCache,
      holds: Map[Ix, Held],
      shared: Shared,
      viewing: Viewing,
      o: Owing
  ): IO[List[Addressed]] = {
    val index = renderer.index
    def rendered(key: Ix): IO[Option[(String, Map[Ix, Held])]] =
      renderer.picks.caseOf(key) match
        case Some((gid, i)) =>
          IO(
            renderer
              .renderCaseTraced(gid, i, shared, viewing)
              .map((_, t) => t.html -> t.claims)
          )
        case None => placed(renderer, cache, index.id(key), shared, viewing)
    def structural(p: HostPlan): IO[List[Addressed]] =
      p.steps.flatTraverse {
        case HostStep.Fill(_) =>
          IO {
            val content = renderer.renderHost(p.gid, shared, viewing)
            List(
              Addressed(
                Patch.Fill(
                  p.host,
                  renderer.hostId(p.gid),
                  content.html,
                  Some(content.shown)
                ),
                content.claims,
                content.seeds
              )
            )
          }
        case HostStep.Place(key, before) =>
          rendered(key).map(_.toList.map { (html, claims) =>
            Addressed(
              Patch.Place(
                p.host,
                before.fold(renderer.hostId(p.gid))(b =>
                  renderer.elementId(index.id(b))
                ),
                html,
                key,
                before
              ),
              claims
            )
          })
        case HostStep.Leave(_) => IO.pure(Nil)
      }
    val leaves = o.plans.flatMap(p =>
      p.steps.collect { case HostStep.Leave(k) =>
        Addressed(Patch.Leave(p.host, index.id(k)))
      }
    )
    for {
      morphs <- o.morphs.traverseFilter(
        morph(renderer, cache, holds, shared, viewing, _)
      )
      placing <- o.plans.flatTraverse(structural)
    } yield {
      val fills = placing.collect { case Addressed(_: Patch.Fill, _, seeds) =>
        seeds
      }
      signalFrame(renderer, shared, viewing.fragments, o, fills)
        ++ morphs ++ leaves ++ placing
    }
  }

  /** The batch's one signal frame (ADR 0017): each signal of the candidate
    * nodes whose own reads a key of the pull names, as computed now, plus the
    * `fills`' seeds. Nothing is compared with what the client has. A forgotten
    * or placed node sends all of its signals: a lost frame owes its node, and a
    * placed member's patch-form bytes carry no seed. Seeds because a fill
    * morphs onto what the page has, and the morph re-applies a seed only where
    * its text changed. First, since the frame is a placed member's only value.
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
    val stamps = HashMap.newBuilder[Ix, Held]
    var any = false
    o.touched.foreach { id =>
      renderer.nodeAt(id, shared) match
        case Some(node) =>
          val now = renderer.signalsOf(id, node, shared, fragments)
          if (now.nonEmpty) {
            val all = o.forgotten(node.ix.toInt) || o.placed.contains(id)
            val reads = renderer.signalReadsOf(id, node, shared)
            var sent = false
            now.foreachEntry { (name, value) =>
              if (all || named(o.keys, reads.getOrElse(name, null))) {
                payload.addOne(name, SlotValue.json(value))
                sent = true
              }
            }
            if (sent) {
              stamps.addOne(node.ix, Held.Stamp)
              any = true
            }
          }
        case None => ()
    }
    fills.foreach(_.foreachEntry { (name, value) =>
      payload.addOne(name, SlotValue.json(value))
      any = true
    })
    if (!any) Nil
    else List(Addressed(Patch.Signals(payload.result()), stamps.result()))
  }

  /** Whether a key names one of `reads`: a field key one of that field's or of
    * the whole entity, an entity key any read of it. No read to match (`null`
    * or empty) is not a miss: its signal moves without a key. A loop, not an
    * iterator chain: per signal, per pull.
    */
  private def named(
      keys: List[SourceKey],
      reads: Array[EntityRead] | Null
  ): Boolean =
    if (reads == null || reads.nn.isEmpty) true
    else {
      val rs = reads.nn
      var ks = keys
      var hit = false
      while (!hit && ks.nonEmpty) {
        ks.head match
          case SourceKey.Entity(id) =>
            var i = 0
            while (!hit && i < rs.length) { hit = rs(i)._1 == id; i += 1 }
          case SourceKey.Field(id, f) =>
            var i = 0
            while (!hit && i < rs.length) {
              val (rid, part) = rs(i)
              hit = rid == id && (part match
                case Part.Whole      => true
                case Part.State      => f == Field.State
                case Part.Attr(name) =>
                  f match
                    case Field.Attr(n) => n == name
                    case Field.State   => false)
              i += 1
            }
          case SourceKey.Var(_) => ()
        ks = ks.tail
      }
      hit
    }

  /** The whole suppression rule, against this viewer's `holds`. */
  private[runtime] def morph(
      renderer: Renderer,
      cache: RenderCache,
      holds: Map[Ix, Held],
      shared: Shared,
      viewing: Viewing,
      id: NodeId
  ): IO[Option[Addressed]] = {
    // Equal byte-slot values, equal patch bytes (`ByteValuesPropertySuite`):
    // what this viewer holds already answers, with no render and no cache
    // lookup. Unequal values are sent: the bytes rarely survive a value change,
    // and a morph to the bytes the client has changes nothing in its DOM.
    renderer.ownValues(id, shared, viewing.fragments) match {
      case Some(own)
          if !holds.get(own.ix).exists(_.values.contains(own.values)) =>
        IO(
          Some(
            Addressed(
              Patch.Morph(cached(renderer, cache, id, own, shared)),
              Map(own.ix -> Held(Some(own.values)))
            )
          )
        )
      case _ => unchanged
    }
  }

  // Shared: the common tick skips every node, and an `IO` each was 1 kB a tick.
  private val unchanged: IO[Option[Addressed]] = IO.pure(None)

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

  /** What a placed member inserts and claims. A member that is a leaf comes
    * through the cache as any target does; one holding nodes renders per viewer
    * with its subtree's claims, since it can show this viewer's choice.
    */
  private def placed(
      renderer: Renderer,
      cache: RenderCache,
      id: NodeId,
      shared: Shared,
      viewing: Viewing
  ): IO[Option[(String, Map[Ix, Held])]] =
    IO(
      if (renderer.memberIsTarget(id))
        renderer
          .ownValues(id, shared, viewing.fragments)
          .map(own =>
            cached(renderer, cache, id, own, shared) ->
              Map(own.ix -> Held(Some(own.values)))
          )
      else
        renderer
          .renderMemberTraced(id, shared, viewing)
          .map(t => t.html -> t.claims)
    )

  /** The page, as a page load paints it, and what it leaves the session
    * holding: one morph.
    */
  private[runtime] def repaint(
      renderer: Renderer,
      shared: Shared,
      viewing: Viewing
  ): (List[SseFrame], Map[Ix, Held]) = {
    val (morph, (held, seeds)) =
      Datastar.patchWritten(s"#${renderer.rootId}")(
        renderer.renderBodyInto(_, shared, viewing)
      )
    // The seeds alone are not enough: the morph re-applies a seed only when
    // its text changed, so on a page that missed frames (a forgotten session,
    // a restart) a value that moved and came back stayed where the frames
    // left it.
    val values = seeds.map((name, v) => name -> SlotValue.json(v))
    (
      morph ::
        Option.when(values.nonEmpty)(Patch.Signals(values).toSse).toList,
      held
    )
  }

  /** Move the lists first, then claim: a fill re-supplies a host and places
    * members in it. Containment is [[TreeIndex.contains]]'s, not id spelling.
    *
    * A host's list ([[Held.shows]]) follows the structural patch that moved it:
    *   - `Fill` drops everything below the host and sets the list;
    *   - `Place` inserts before its anchor, or last, and an anchor the list
    *     lacks makes the list unknown;
    *   - `Leave` drops the subtree of each clause of the key and takes it out
    *     of the list.
    *
    * A host with no entry has no list to move, and a `Place` into one leaves it
    * so: its next fill sets one.
    *
    * Every entry `patch` touches, the host's included, is stamped with `send`,
    * the batch carrying it ([[Held.sent]]).
    */
  def applied(index: TreeIndex, send: Long)(
      holds: Map[Ix, Held],
      patch: Addressed
  ): Map[Ix, Held] = {
    val structural = patch.patch match
      case Patch.Fill(host, _, _, shows) =>
        showing(
          holds.filterNot((ix, _) => ix != host && index.contains(host, ix)),
          host,
          send
        )(_ => shows)
      case Patch.Place(host, _, _, shown, before) =>
        showing(holds, host, send)(_.flatMap(placedIn(_, shown, before)))
      case Patch.Leave(host, key) =>
        val keys = index.ixsOf(key)
        // A member's range, not a scan of every hold: a reorder sends one
        // leave per moved member.
        showing(holds -- keys.iterator.flatMap(index.subtree), host, send)(
          _.map(_.filterNot(ix => keys.contains(ix)))
        )
      case _ => holds
    // Merged per node: a morph says nothing about a host's list ([[Held.merge]]).
    patch.establishes.foldLeft(structural) { case (acc, (ix, established)) =>
      val later = established.copy(sent = send)
      acc.updated(ix, acc.get(ix).fold(later)(_.merge(later)))
    }
  }

  /** `host`'s list through `change`; a host with no entry keeps none unless
    * `change` makes a list from nothing, as a fill does.
    */
  private def showing(holds: Map[Ix, Held], host: Ix, send: Long)(
      change: Option[IArray[Ix]] => Option[IArray[Ix]]
  ): Map[Ix, Held] =
    holds.get(host) match
      case Some(held) =>
        holds.updated(host, held.copy(shows = change(held.shows), sent = send))
      case None =>
        change(None).fold(holds)(list =>
          holds.updated(host, Held(shows = Some(list), sent = send))
        )

  private def placedIn(
      list: IArray[Ix],
      shown: Ix,
      before: Option[Ix]
  ): Option[IArray[Ix]] =
    before match
      case None         => Some(list :+ shown)
      case Some(anchor) =>
        val at = list.indexOf(anchor)
        Option.when(at >= 0)(list.take(at) ++ (shown +: list.drop(at)))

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
