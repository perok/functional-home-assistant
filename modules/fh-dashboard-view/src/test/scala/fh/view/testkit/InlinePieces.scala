package fh.view.testkit

import fh.view.build.Minifier
import fh.view.model.Dashboard

/** Every inline piece a compiled dashboard serves, its theme's included. */
object InlinePieces {
  def of(v: Dashboard.Validated): List[(String, Minifier.Piece)] =
    Minifier.piecesOf(v.ready.css, v.ready.cards) ++
      Minifier.themePieces(v.ready.theme.styles, v.ready.theme.inlineScripts)
}
