package fh.view.runtime

import fh.view.model.{Ix, NodeId, SetId}

import scala.collection.immutable.BitSet
import scala.jdk.CollectionConverters.*

/** What tests and benches ask of a renderer's source index directly. The
  * runtime asks the same through `Renderer.step` and `Renderer.owedBy`, per key
  * and per screen, so none of these has a caller there.
  */
extension (r: Renderer)

  private def readersOf(entityId: String): List[Reader] =
    r.sourceIndex.readersOrNull(SourceKey.Entity(entityId)) match
      case null       => Nil
      case x: Readers => x.all

  /** The static cards in `container` with a slot reading `entityId`. */
  def containerComponentsFor(container: Ix, entityId: String): Set[NodeId] =
    readersOf(entityId).collect {
      case Reader(
            Place.Tree(c, card),
            Out.Html | Out.Signal(_)
          ) if c == container =>
        card
    }.toSet

  /** The page's own static nodes reading `entityId`, in no case. */
  def componentsFor(entityId: String): Set[NodeId] =
    containerComponentsFor(r.picks.pageRoot, entityId)

  /** The sets whose nodes slot `changes` reach, under a root `within` holds and
    * on the page as `shared` has it, as a pull's candidates take them; sorted
    * by id.
    */
  def affectedSetsWithin(
      changes: List[StateChange],
      within: Ix => Boolean,
      shared: Shared = Shared.of(Map.empty)
  ): List[SetId] = {
    // The sets the step works out for them, as the step looks them up
    // ([[Decided.dirtiedBy]]); each reached through its own key's host.
    val decided =
      if (r.owns(shared)) shared.here.decided
      else r.shared(StoreState(Map.empty, 1L, SourceLog.empty)).here.decided
    var found: List[SetId] = Nil
    changes.foreach { c =>
      val keys = c match
        case StateChange.Moved(_, was, now) =>
          StateStore.moved(r.watched, was, now, None)
        case StateChange.Removed(e, _) => List(SourceKey.Entity(e))
      decided.dirtiedBy(keys).sets.foreach { n =>
        val set = r.members.setAt(n)
        r.sourceIndex.readersOrNull(SourceKey.Set(n)) match
          case null        => ()
          case rs: Readers =>
            rs.all.foreach { reader =>
              if (!found.contains(set)) {
                var on = false
                reader.at match
                  case Place.Tree(c, _) => on = within(c)
                  case p: Place.Member  =>
                    r.members.reach(p, within, shared)(_ => on = true)
                  case p: Place.Members =>
                    r.members.reach(p, within, shared)(_ => on = true)
                if (on) found = set :: found
              }
            }
      }
    }
    if (found.isEmpty) Nil else found.sortBy(id => id: String)
  }

  /** Every card and host card `keys` reach on a screen showing `open`. */
  def owedNodes(
      keys: List[SourceKey],
      open: BitSet,
      shared: Shared
  ): Set[NodeId] = {
    val o = r.owedBy(keys, open, shared)
    o.cards.keySet.asScala.toSet ++ o.hosts.map(r.picks.hostOf)
  }
