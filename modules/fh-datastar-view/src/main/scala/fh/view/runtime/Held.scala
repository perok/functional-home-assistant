package fh.view.runtime

import fh.view.model.{Ix, SignalId, SlotValue}

/** What one client has for one node: the byte-slot values its bytes were
  * rendered from ([[Renderer.byteSlotValues]]) and its signal values (ADR
  * 0017). One map keyed by the node's [[fh.view.model.Ix]], so a host fill's
  * invalidation is the containment test `Patches.applied` already runs.
  * `values` is optional because a signal frame establishes only the signals.
  *
  * `shows`, on a host (a set or a pick): the root of each thing it shows, in
  * the order sent. `None` is unknown, never empty; arrays compare by reference,
  * so read it through `toList`.
  *
  * `sent`: the newest send that touched any of it ([[Patches.applied]]), or
  * [[Held.Painted]] for what the session's painting left. A reconnect echoing
  * send `n` forgets every entry sent after it ([[Held.upTo]]): one stamp, not
  * one per fact, since forgetting costs only a resend, and a removal always
  * moves its host's list, so the host's stamp covers what went (ADR 0011).
  */
private[runtime] case class Held(
    values: Option[ByteValues] = None,
    signals: Map[SignalId, SlotValue] = Map.empty,
    shows: Option[IArray[Ix]] = None,
    sent: Long = Held.Painted
) {

  /** `later` says nothing by being absent, so re-sending one of two signals
    * cannot drop the other, and a morph leaves the host's list alone; new bytes
    * bring their own values.
    */
  def merge(later: Held): Held =
    Held(
      later.values.orElse(values),
      signals ++ later.signals,
      later.shows.orElse(shows),
      math.max(sent, later.sent)
    )
}

private[runtime] object Held {

  /** Below any send a resume accepts: an echo older than the painting repaints
    * ([[Opening.of]]).
    */
  val Painted: Long = -1L

  /** What a page that applied send `n` and nothing after still holds. */
  def upTo(holds: Map[Ix, Held], n: Long): Map[Ix, Held] =
    holds.filter((_, h) => h.sent <= n)
}
