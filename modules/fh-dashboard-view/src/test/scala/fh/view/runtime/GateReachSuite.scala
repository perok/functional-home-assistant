package fh.view.runtime

import fh.view.model.*
import fh.view.testkit.{Slots, TestCard}

/** A slot reads its `valueWhile`, not the keys only that reads: a gate that
  * came out the same reaches nothing, and one that changed sends the slot. A
  * signal slot, since its value is sent uncompared: a byte slot reached for
  * nothing is still hidden by what the session holds.
  */
class GateReachSuite extends ServerHarness {

  // Holds while the door is anything but off.
  private val doorNotOff = ValueExpr(
    Value.Entity(Some("binary_sensor.door"), Part.State),
    List(Step.Compare(Op.Ne, Value.Literal(Lit.Text("off"))))
  )

  private val dash = Dashboard(
    cards = Map(
      "gated" -> TestCard("<b {{{of.bind}}}>{{of}}</b>"),
      "box" -> TestCard("<div>{{{children}}}</div>", regions = Set("children"))
    ),
    card = LayoutNode.Component(
      "box",
      slots = Slots.kids(
        LayoutNode.Component(
          "gated",
          slots = Slots.values(
            Map(
              "of" -> TemplateSlot(
                ValueExpr(Value.Entity(Some("sensor.left"), Part.State)),
                valueWhile = Some(doorNotOff),
                signal = Some(SignalBind.Text)
              )
            )
          )
        )
      ),
      id = Some("panel")
    )
  )

  test("a gate that came out the same reaches nothing; one that moved does") {
    live(
      dash,
      Map(
        "sensor.left" -> es("sensor.left", "46"),
        "binary_sensor.door" -> es("binary_sensor.door", "on")
      )
    ) { ts =>
      for {
        v <- ts.viewer()
        same <- v.change(es("binary_sensor.door", "open"))
        closed <- v.change(es("binary_sensor.door", "off"))
        opened <- v.change(es("binary_sensor.door", "on"))
      } yield {
        assertEquals(same, Nil)
        assert(closed.exists(_.render.contains("\"\"")), clue = closed)
        assert(opened.exists(_.render.contains("\"46\"")), clue = opened)
      }
    }
  }
}
