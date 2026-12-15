package fh.view.runtime

import fh.view.model.Ix

/** What one client has for one node: the byte-slot values its bytes were
  * rendered from ([[Renderer.byteSlotValues]]). One map keyed by the node's
  * [[fh.view.model.Ix]], so a host fill's invalidation is the containment test
  * `Patches.applied` already runs. Signal values are not held: every pull sends
  * the signals a key names (ADR 0017).
  *
  * `shows`, on a host (a set or a pick): the root of each thing it shows, in
  * the order sent, which tells a fill what it drops. `None` is unknown, never
  * empty; arrays compare by reference, so read it through `toList`.
  */
private[runtime] case class Held(
    values: Option[ByteValues] = None,
    shows: Option[IArray[Ix]] = None
) {

  /** `later` says nothing by being absent: a morph leaves the host's list
    * alone, a list change the bytes.
    */
  def merge(later: Held): Held =
    Held(later.values.orElse(values), later.shows.orElse(shows))
}
