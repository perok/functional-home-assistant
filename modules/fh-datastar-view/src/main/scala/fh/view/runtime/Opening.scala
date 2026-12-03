package fh.view.runtime

/** What a (re)connecting client is sent first (ADR 0011): a '''reload''' when
  * the head's unpatchable part moved ([[Renderer.headHash]]) or the slug
  * failed, a '''resume''' when the cursor names a number this session's page
  * can have reached, else a '''repaint''' — always correct, where a wrong
  * resume is silently stale forever.
  */
private[runtime] enum Opening {
  case Reload

  /** `lost`: the number the page did reach, when the session sent past it.
    * `None` is a page that applied everything sent, so an ordinary pull.
    */
  case Resume(lost: Option[Long])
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

  /** An echo from before the painting, which describes a DOM it replaced, or of
    * a number never sent.
    */
  case UnknownSend
}

private[runtime] object Opening {

  def of(
      serving: Option[Renderer.Stamp],
      cursor: Option[Server.Cursor],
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
              else Resume(Option.when(c.send < s.sent)(c.send))
            case Painter.By(_, _) => Repaint(RepaintReason.HeldElsewhere)
            case _                => Repaint(RepaintReason.Unpainted)
    }
}
