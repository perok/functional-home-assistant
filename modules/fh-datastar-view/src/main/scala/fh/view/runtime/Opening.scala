package fh.view.runtime

import fh.view.model.Ix

/** What a (re)connecting client is sent first (ADR 0011): a '''reload''' when
  * the head's unpatchable part moved ([[Renderer.headHash]]) or the slug
  * failed, a '''resume''' when the cursor provably names what this DOM holds,
  * else a '''repaint''' — always correct, where a wrong resume is silently
  * stale forever.
  */
private[runtime] enum Opening {
  case Reload

  /** Over `holds`: the session's, or a kept batch's when the cursor echoes one
    * before `told`'s ([[Kept]]).
    */
  case Resume(from: Long, holds: Map[Ix, Held])
  case Repaint(reason: RepaintReason)
}

/** Why a cursor does not name what its DOM holds. `Patches.resume` is total, so
  * only these global reasons repaint.
  */
private[runtime] enum RepaintReason {
  case NoCursor

  /** A restart's or a swap's: the cursor quotes another log, or the log read is
    * one the serving renderer does not number (the next renderer's).
    */
  case OtherLog

  /** A rewound counter. */
  case AheadOfStore

  /** From before a stretch nobody watched. */
  case BeforeGap

  /** `holds` records what was SENT, and a batch's number rides last in it, so
    * an echo behind `told`'s means claimed bytes were lost ([[Told]]); this
    * one's batch is no longer [[Kept]].
    */
  case BehindTold

  case HeldElsewhere
}

private[runtime] object Opening {

  def of(
      serving: Option[Renderer.Stamp],
      cursor: Option[Server.Cursor],
      reconnect: Boolean,
      log: FragmentLog,
      storeVersion: Long,
      s: SessionState
  ): Opening =
    serving.fold(Reload) { r =>
      cursor match
        case Some(c) if c.headHash != r.headHash => Reload
        case None    => Repaint(RepaintReason.NoCursor)
        case Some(c) =>
          val heldElsewhere = s.painter match
            case Painter.By(p) => !(p eq r)
            case _             => false
          if (c.logId != log.id) Repaint(RepaintReason.OtherLog)
          else
            log.cannotResume(r, c.version) match
              case Some(why) => Repaint(why)
              case None      =>
                val holds =
                  if (c.batch < s.told.batch) s.kept.holdsOf(c.batch)
                  else Some(s.holds)
                if (c.version > storeVersion)
                  Repaint(RepaintReason.AheadOfStore)
                else
                  holds match
                    case None => Repaint(RepaintReason.BehindTold)
                    case Some(_) if heldElsewhere =>
                      Repaint(RepaintReason.HeldElsewhere)
                    case Some(h) => Resume(resumeFrom(c, reconnect), h)
    }

  /** A reconnect's cursor (signals) may hold only part of version V — one
    * version can produce several batches — so it resumes from V. A document's
    * (query params) was rendered from one snapshot and has all of V, so it
    * resumes from V + 1.
    */
  def resumeFrom(c: Server.Cursor, reconnect: Boolean): Long =
    if (reconnect) c.version else c.version + 1
}
