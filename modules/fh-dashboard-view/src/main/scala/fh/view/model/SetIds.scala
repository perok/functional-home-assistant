package fh.view.model

/** A node known to be a candidate set, at any depth. The only way to get one
  * for an arbitrary id is [[fh.view.runtime.decide.MemberGraph.setContainer]]:
  * asking the static index instead missed nested sets and silently emitted no
  * patches.
  *
  * Consumers are protected; the mint is a guardrail, not a proof — a `Fill.Set`
  * is an ordinary case class, and `TestIds.setId` fabricates one on purpose.
  */
opaque type SetId <: NodeId = NodeId

object SetId {

  /** `set` is not read: it is evidence the caller has a reason to mint. */
  private[view] def of(
      id: NodeId,
      @annotation.unused set: Fill.Set | Ready.SetFill
  ): SetId = id
}

/** A materialised member; minted only by
  * [[fh.view.runtime.decide.MemberGraph]], from a member's node.
  */
opaque type MemberId <: NodeId = NodeId

object MemberId {
  private[view] def of(id: NodeId): MemberId = id
}
