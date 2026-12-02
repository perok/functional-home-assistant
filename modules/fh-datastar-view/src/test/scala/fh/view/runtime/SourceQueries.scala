package fh.view.runtime

import fh.view.model.{Ix, NodeId, SetId}

/** What tests and benches ask of a renderer's source index directly. The
  * runtime asks the same through `Renderer.step` and `Renderer.owedBy`, per key
  * and per screen, so none of these has a caller there.
  */
extension (r: Renderer)

  /** The static nodes in `container` reading `entityId`. */
  def containerComponentsFor(container: Ix, entityId: String): Set[NodeId] =
    r.sourceIndex.entity(entityId).components.getOrElse(container, Set.empty)

  /** The page's own static nodes reading `entityId`, in no case. */
  def componentsFor(entityId: String): Set[NodeId] =
    containerComponentsFor(r.picks.pageRoot, entityId)

  /** The sets `changes` dirty, under a root `within` holds and on the page as
    * `shared` has it, as a pull's candidates take them; sorted by id.
    */
  def affectedSetsWithin(
      changes: List[StateChange],
      within: Ix => Boolean,
      shared: Shared = Shared.of(Map.empty)
  ): List[SetId] =
    r.members
      .setsShownWithin(
        changes
          .flatMap(c => r.sourceIndex.entity(c.entityId).dirtiedSets)
          .distinct,
        within,
        shared
      )
      .toList
      .sortBy(id => id: String)
