package fh.view.runtime

import fh.view.fetch.Provider
import fh.view.history.HistoryProvider
import fh.view.runtime.editor.EditorProvider

/** Every provider there is: what a dashboard may ask of, and what
  * [[ServerApp.assemble]] starts.
  */
private[view] object ShippedProviders {

  /** What each of [[all]] takes to start. */
  final case class Needs(
      history: HistoryProvider.Needs,
      editor: EditorProvider.Needs
  )

  private final class Listed[N](
      val provider: Provider[N, ?],
      needs: Needs => N
  ) {
    def placed(mounts: Mounts, all: Needs): Provider.Placed =
      mounts.place(provider, needs(all))
  }

  private val listed = List(
    Listed(HistoryProvider, _.history),
    Listed(EditorProvider, _.editor)
  )

  val all: List[Provider[?, ?]] = listed.map(_.provider)

  def start(mounts: Mounts, needs: Needs): List[Provider.Placed] =
    listed.map(_.placed(mounts, needs))
}
