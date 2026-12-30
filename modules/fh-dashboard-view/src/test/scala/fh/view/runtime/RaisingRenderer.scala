package fh.view.runtime

import fh.view.model.{Dashboard, SlotValue}
import fh.view.runtime.decide.{Evaluator, Shared}
import fh.view.runtime.render.{Planned, Renderer}

/** Raises for every value read from an entity in state `at`, and keeps its
  * cards' failures as a served one does.
  */
object RaisingRenderer {

  val Message = "no <value> & no card"

  def apply(v: Dashboard.Validated, at: String): Renderer =
    new Renderer(v) {
      override def resolveStateSlotValue(
          srcEntity: Option[String],
          source: Planned.Live,
          shared: Shared,
          in: Evaluator.Lookup
      ): SlotValue =
        if (srcEntity.flatMap(shared.states.get).exists(_.state == at))
          sys.error(Message)
        else super.resolveStateSlotValue(srcEntity, source, shared, in)
    }
}
