package fh.view.runtime

import fh.view.model.Ix

import scala.collection.immutable.BitSet

/** What a (re)connecting client is sent first (ADR 0011): a '''reload''' when
  * the head's unpatchable part moved ([[Renderer.headHash]]) or the slug
  * failed, a '''resume''' when the cursor names a send this session's holds
  * build on, else a '''repaint''' — always correct, where a wrong resume is
  * silently stale forever.
  */
private[runtime] enum Opening {
  case Reload

  /** Over what a page that applied the echoed send still holds ([[Held.upTo]]):
    * the `forgotten` places are owed again, beside what the log names after the
    * session's position.
    */
  case Resume(holds: Map[Ix, Held], forgotten: BitSet)
  case Repaint(reason: RepaintReason)
}

/** Why a cursor does not name what its DOM holds. `Patches.resume` is total, so
  * only these global reasons repaint.
  */
private[runtime] enum RepaintReason {
  case NoCursor

  /** The session painted nothing this server can resume: one minted for a
    * `conn` it forgot (a restart, a reap), or one told to reload.
    */
  case Unpainted

  /** Painted under another renderer than the one serving: an `Ix` is one
    * renderer's.
    */
  case HeldElsewhere

  /** The log read is one the serving renderer does not number (the next
    * renderer's).
    */
  case OtherLog

  /** The log no longer describes what came after the session's position: a
    * stretch nobody watched, or a log not yet seeded.
    */
  case BeforeGap

  /** An echo of no send this painting's holds build on: one before the
    * painting, which describes a DOM it replaced, or one never sent.
    */
  case UnknownSend
}

private[runtime] object Opening {

  def of(
      serving: Option[Renderer.Stamp],
      cursor: Option[Server.Cursor],
      log: FragmentLog,
      s: SessionState
  ): Opening =
    serving.fold(Reload) { r =>
      cursor match
        case Some(c) if c.headHash != r.headHash => Reload
        case None    => Repaint(RepaintReason.NoCursor)
        case Some(c) =>
          s.painter match
            case Painter.By(p, painted) if p eq r =>
              if (c.send < painted || c.send > s.sent)
                Repaint(RepaintReason.UnknownSend)
              else
                log
                  .cannotResume(r, s.position)
                  .fold {
                    val kept = Held.upTo(s.holds, c.send)
                    Resume(
                      kept,
                      s.holds.keysIterator
                        .collect { case ix if !kept.contains(ix) => ix.toInt }
                        .to(BitSet)
                    )
                  }(Repaint(_))
            case Painter.By(_, _) => Repaint(RepaintReason.HeldElsewhere)
            case _                => Repaint(RepaintReason.Unpainted)
    }
}
