package fh.view.runtime.session

import fh.view.runtime.http.PageWire
import fh.view.runtime.render.Renderer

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
}

private[runtime] object Opening {

  /** `marked`: the number the serving renderer's marker was logged at; a
    * session that painted nothing resumes a page echoing it or later, up to
    * `head`, from the shared log alone. `None` resumes no such page.
    */
  def of(
      serving: Option[Renderer.Stamp],
      cursor: Option[PageWire.Cursor],
      s: SessionState,
      marked: Option[Long],
      head: Long
  ): Opening =
    serving.fold(Reload) { r =>
      cursor match
        case Some(c) if c.reloadHash != r.reloadHash => Reload
        case None    => Repaint(RepaintReason.NoCursor)
        case Some(c) =>
          s.painter match
            case Painter.By(p, painted) if p eq r =>
              if (c.send.behind(painted) || s.sent.behind(c.send))
                Repaint(RepaintReason.UnknownSend)
              else Resume(Option.when(c.send.behind(s.sent))(c.send))
            case Painter.By(_, _) => Repaint(RepaintReason.HeldElsewhere)
            // The marker is a store event: only the store's number meets it.
            case Painter.Unpainted
                if marked.exists(_ <= c.send.store) && c.send.store <= head =>
              Resume(Some(c.send))
            case _ => Repaint(RepaintReason.Unpainted)
    }
}
