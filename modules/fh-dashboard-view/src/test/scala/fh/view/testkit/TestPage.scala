package fh.view.testkit

import fh.view.model.{Dashboard, LayoutNode}

/** The page `entry.pkl` builds around a dashboard, for a fixture built in
  * Scala: the library's own page and frame cards, taken from a built snippet,
  * with the fixture's card in the frame's `<main>` (named as the library names
  * it, unless it names its own).
  */
object TestPage:

  private lazy val shell: Dashboard = PklFixture.snippet("card = c.column")

  def around(d: Dashboard): Dashboard =
    val placeholder = PklFixture.body(shell)
    val body = d.card match
      case c: LayoutNode.Component if c.id.isEmpty =>
        c.copy(id = placeholder.id)
      case other => other
    d.copy(
      cards = shell.cards.removed(placeholder.card) ++ d.cards,
      card = PklFixture.withBody(shell, body).card
    )

  /** A built dashboard's popups by id: the cases of the page's `popups` match
    * (`components/popup.pkl`).
    */
  def popups(d: Dashboard): Map[String, LayoutNode.Component] =
    d.index.all
      .map(d.index.node)
      .filter(_.card == "popup")
      .flatMap(n => n.id.map(_ -> n))
      .toMap
