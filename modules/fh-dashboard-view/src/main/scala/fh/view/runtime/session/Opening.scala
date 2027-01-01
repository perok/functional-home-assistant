package fh.view.runtime.session

import fh.view.runtime.decide.Painter
import fh.view.runtime.decide.{PagePart, Reached, Stamp}
import cats.data.NonEmptyList

/** What a (re)connecting client is sent first (ADR 0011): a '''reload''' when
  * the head's unpatchable part moved ([[Renderer.reloadHash]]) or the slug
  * failed, a '''resume''' when the cursor names a number this session's page
  * can have reached, or a forgotten session's page one the shared log still
  * reaches under the renderer that painted it, else a '''repaint''' — always
  * correct, where a wrong resume is silently stale forever.
  */
private[runtime] enum Opening {
  case Reload

  /** `lost`: where the page did reach, when the session sent past it. `None` is
    * a page that applied everything sent, so an ordinary pull.
    */
  case Resume(lost: Option[Reached])
  case Repaint(reason: RepaintReason)
}

/** Why a cursor does not name what its DOM holds. `Patches.resume` is total, so
  * only these global reasons repaint.
  */
private[runtime] enum RepaintReason {

  /** Or one with no numbers for this part: a page open across an upgrade that
    * changed the cursor's shape.
    */
  case NoCursor

  /** The session painted nothing this server can resume: one minted for a
    * `conn` it forgot (a restart, a reap) whose page echoes a number before the
    * serving renderer's marker or past the head, or one told to reload.
    */
  case Unpainted

  /** Painted under another renderer than the one serving: an `Ix` is one
    * renderer's.
    */
  case HeldElsewhere

  /** An echo from before the painting, which describes a DOM it replaced, or of
    * a number never sent.
    */
  case UnknownSend

  /** The part it is in repaints, and it with that. */
  case InRepainted

  /** Another dashboard's, which the page navigated to. */
  case Navigated
}

private[runtime] object Opening {

  /** One part as a stream finds it. `marked`: the number the serving renderer's
    * marker was logged at; a part that painted nothing resumes a page echoing
    * it or later, up to the store's newest, from the shared log alone. `None`
    * resumes no such page.
    */
  final case class Found(
      part: PagePart,
      serving: Stamp,
      marked: Option[Long]
  )

  /** What each part opens with, outermost first. A part that repaints takes
    * everything in it along, and a reload is the whole page's: `reloadHash` is
    * its one head's.
    */
  def ofPage(
      reloadHash: String,
      cursor: Option[PageWire.Cursor],
      found: NonEmptyList[Found],
      newest: Long
  ): NonEmptyList[Opening] =
    if (cursor.exists(_.reloadHash != reloadHash)) found.map(_ => Reload)
    else
      within(
        found
          .map(f => ofPart(f, cursor.flatMap(_.sendOf(f.part.place)), newest))
      )

  /** On the page's own stream, where nothing sent is lost: a part the target
    * shares with the page left goes on, the rest are painted.
    */
  def ofNavigation(found: NonEmptyList[Found]): NonEmptyList[Opening] =
    within(
      found.map(f =>
        if (f.part.paintedBy(f.serving)) Resume(None)
        else Repaint(RepaintReason.Navigated)
      )
    )

  private def within(alone: NonEmptyList[Opening]): NonEmptyList[Opening] =
    NonEmptyList(
      alone.head,
      alone.tail
        .scanLeft(alone.head) {
          case (Repaint(_), _) => Repaint(RepaintReason.InRepainted)
          case (_, own)        => own
        }
        .tail
    )

  private def ofPart(
      found: Found,
      echoed: Option[Reached],
      newest: Long
  ): Opening =
    echoed.fold(Repaint(RepaintReason.NoCursor)) { send =>
      found.part.painter match
        case Painter.By(p, painted) if p eq found.serving =>
          val sent = found.part.sent
          if (send.behind(painted) || sent.behind(send))
            Repaint(RepaintReason.UnknownSend)
          else Resume(Option.when(send.behind(sent))(send))
        case Painter.By(_, _) => Repaint(RepaintReason.HeldElsewhere)
        // The marker is a store event: only the store's number meets it.
        case Painter.Unpainted
            if found.marked.exists(_ <= send.store) && send.store <= newest =>
          Resume(Some(send))
        case _ => Repaint(RepaintReason.Unpainted)
    }
}
