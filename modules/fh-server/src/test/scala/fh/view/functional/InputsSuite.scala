package fh.view.functional

import fh.view.runtime.decide.VarKey
import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import fh.view.model.NodeId
import fh.view.runtime.TestServer
import fh.view.testkit.{HouseFixture, PklFixture}
import io.circe.Json

import scala.concurrent.duration.*

/** A node's inputs, from a real Pkl entry: a live count read by name in a
  * slot's CEL, carried as one display signal. The contract is partly negative —
  * a tick that leaves the count alone must send nothing — so the flip test is
  * the control that shows the harness would have seen it.
  */
class InputsSuite extends DumpOnTimeout {

  private val kitchen = HouseFixture.kitchenLight
  private val living = HouseFixture.livingRoomLight

  private val counted =
    """#"string(lights_on) + ' / ' + string(lights_total) + ' on'"#"""

  private def button(
      label: String,
      expr: String = counted,
      over: String = "lights"
  ): String =
    s"""    ((c.button("$label", c.view.closePopup())) {
       |      inputs {
       |        ["lights_on"] = q.from($over).where(q.eq(q.stateProp, "on")).count()
       |        ["lights_total"] = $over.length
       |      }
       |    }).secondary(c.expr($expr))""".stripMargin

  private def entry(body: String): String =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/core/slot.pkl" as slotMod
       |import "@fh-dashboard/core/predicate.pkl" as pred
       |import "@fh-dashboard/core/simple.pkl" as simpleMod
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |
       |local lights = List(
       |  dump.entities.${kitchen.dumpKey},
       |  dump.entities.${living.dumpKey}
       |)
       |
       |card = (c.column) {
       |  children {
       |$body
       |  }
       |}
       |""".stripMargin

  private def withServer[A](body: String)(
      f: TestServer => IO[A]
  ): IO[A] =
    TestServer
      .fromWorkspace(
        "expression-values",
        entry(body),
        List(kitchen, living)
      )
      .use(f)
      .timeout(60.seconds)

  private def secondarySignals(html: String): List[String] =
    """<span class="fh-sub fh-text"><span class="fh-text-run" data-text="\$([^"]+)">""".r
      .findAllMatchIn(html)
      .map(_.group(1))
      .toList

  private def onlySignal(html: String): String =
    secondarySignals(html).distinct match
      case List(s) => s
      case other   => fail("expected one bound secondary", clues(other, html))

  test("the document carries the count, bound to its signal") {
    withServer(button("Stue"))(_.page()).map { html =>
      assert(onlySignal(html).nonEmpty, clue = html)
      assert(html.contains(">1 / 2 on</span>"), clue = html)
    }
  }

  test("a counted light turning on sends a frame, not the line") {
    withServer(button("Stue")) { ts =>
      for {
        html <- ts.page()
        sig = onlySignal(html)
        sent <- ts.sentAfter(ts.change(living.entityId, "on"))
      } yield {
        assert(
          sent.contains(sig.split('.').last + "\":\"2 / 2 on\""),
          clue = sent
        )
        assert(!sent.contains("fh-sub"), clue = sent)
      }
    }
  }

  test("present() reaches CEL as the ids present, and follows a light") {
    val body =
      s"""    ((c.button("Stue", c.view.closePopup())) {
         |      inputs {
         |        ["lit"] = q.from(lights).where(q.eq(q.stateProp, "on")).present()
         |      }
         |    }).secondary(c.expr(#"lit.join(', ')"#))""".stripMargin
    val both = s"${kitchen.entityId}, ${living.entityId}"
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sig = onlySignal(html)
        sent <- ts.sentAfter(ts.change(living.entityId, "on"))
      } yield {
        assert(html.contains(s">${kitchen.entityId}</span>"), clue = html)
        assert(
          sent.contains(s"${sig.split('.').last}\":\"$both\""),
          clue = sent
        )
      }
    }
  }

  test("a brightness tick on a counted light sends nothing for the count") {
    val dimmer =
      kitchen.copy(attributes =
        kitchen.attributes + ("brightness" -> Json.fromInt(40))
      )
    withServer(button("Stue")) { ts =>
      for {
        html <- ts.page()
        sig = onlySignal(html)
        sent <- ts.sentAfter(ts.frame(dimmer))
      } yield assert(!sent.contains(sig.split('.').last), clue = sent)
    }
  }

  test("two nodes saying the same thing over the same values share a signal") {
    withServer(button("Stue") + "\n" + button("Gang"))(_.page()).map { html =>
      val sigs = secondarySignals(html)
      assertEquals(sigs.size, 2, clue = html)
      assertEquals(sigs.distinct.size, 1, clue = sigs)
    }
  }

  test("the same expression over different values is two signals") {
    val body =
      button("Stue") + "\n" +
        button("Kjøkken", over = s"List(dump.entities.${kitchen.dumpKey})")
    withServer(body)(_.page()).map { html =>
      assertEquals(secondarySignals(html).distinct.size, 2, clue = html)
    }
  }

  test("inside a popup, the count is live while the popup is open") {
    // The floors-popup shape this was built for: the tally's entities must
    // reach a case the page does not show.
    val open = "?v.expression_values_root.popups=floors"
    // A stream carries a choice as its committed signal, as a reconnect does.
    val carried = "?datastar=" + java.net.URLEncoder.encode(
      s"""{"${VarKey(
          NodeId.derived("expression_values_root"),
          "popups"
        ).committedSignal}":"floors"}""",
      "UTF-8"
    )
    withServer(
      s"""    c.button("Floors", c.view.popup("floors",
         |${button("Stue")}
         |    ))""".stripMargin
    ) { ts =>
      for {
        html <- ts.page(open)
        sig = onlySignal(html)
        client <- ts.connect(carried)
        _ <- client.drain
        _ <- ts.change(living.entityId, "on")
        sent <- client.drain.map(_.flatMap(_.data).mkString("\n"))
      } yield {
        assert(html.contains(">1 / 2 on</span>"), clue = html)
        assert(
          sent.contains(sig.split('.').last + "\":\"2 / 2 on\""),
          clue = sent
        )
        assert(!sent.contains("fh-sub"), clue = sent)
      }
    }
  }

  test("on a candidate set's member, the count is live") {
    val body =
      s"""    q.from(List(dump.entities.${kitchen.dumpKey})).render((e) ->
         |${button("Stue")}
         |    ).build()""".stripMargin
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sig = onlySignal(html)
        sent <- ts.sentAfter(ts.change(living.entityId, "on"))
      } yield {
        assert(html.contains(">1 / 2 on</span>"), clue = html)
        assert(
          sent.contains(sig.split('.').last + "\":\"2 / 2 on\""),
          clue = sent
        )
      }
    }
  }

  private def valueErrors(value: String, expr: String): List[String] =
    errorsOf(
      s"""    ((c.button("Stue", c.view.closePopup())) {
         |      inputs { ["v"] = $value }
         |    }).secondary(c.expr(#"$expr"#))""".stripMargin
    )

  test("a Float is a double even when whole, and an Int an int") {
    assertEquals(valueErrors("2.0", "string(v + 0.5)"), Nil)
    assert(
      valueErrors("2", "string(v + 0.5)").exists(
        _.contains("no matching overload")
      ),
      clue = "an Int must not take a double operand"
    )
  }

  test("a slot read once cannot read a live count") {
    val body =
      """    ((c.button("Stue", c.view.closePopup())) {
        |      inputs { ["n"] = q.from(lights).where(q.eq(q.stateProp, "on")).count() }
        |    }).secondary(new slotMod.Reading { entityId = lights.first.entity_id; steps { simpleMod.cel("string(n)") }; reads = "once" })""".stripMargin
    val errs = errorsOf(body)
    assert(errs.exists(_.contains("would show the first count forever")), errs)
  }

  private def errorsOf(body: String): List[String] =
    PklFixture
      .buildDashboard("expression-values", entry(body))
      .validate()

  private def anyOn(value: String): String =
    s"""    ((c.button("Stue", c.view.closePopup())) {
       |      inputs { ["any_on"] = $value }
       |    }).secondary(c.expr("any_on ? 'Some on' : 'All off'"))""".stripMargin

  test(
    "a condition is a bool value, and its flip sends a frame, not the line"
  ) {
    val body = anyOn("q.from(lights).where(q.eq(q.stateProp, \"on\")).any()")
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sig = onlySignal(html)
        sent <- ts.sentAfter(ts.change(kitchen.entityId, "off"))
      } yield {
        assert(html.contains(">Some on</span>"), clue = html)
        assert(
          sent.contains(sig.split('.').last + "\":\"All off\""),
          clue = sent
        )
        assert(!sent.contains("fh-sub"), clue = sent)
      }
    }
  }

  test("a condition on one named entity is a value too") {
    val body =
      anyOn(s"""q.entity(dump.entities.${living.dumpKey}).stateIs("on")""")
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sent <- ts.sentAfter(ts.change(living.entityId, "on"))
      } yield {
        assert(html.contains(">All off</span>"), clue = html)
        assert(sent.contains("\"Some on\""), clue = sent)
      }
    }
  }

  test("a condition comparing an entity it does not name fails the build") {
    val errs = errorsOf(
      anyOn("""new pred.Cmp { op = "eq"; value = "on" }""")
    )
    assert(errs.exists(_.contains("does not name")), errs)
  }

  test(
    "an expression naming a value the node does not declare fails the build"
  ) {
    val errs = errorsOf(button("Stue", "#\"string(lights_off)\"#"))
    assert(
      errs.exists(_.contains("undeclared reference to 'lights_off'")),
      errs
    )
  }

  test("a value the expression cannot use as typed fails the build") {
    val errs = errorsOf(button("Stue", "#\"lights_on + ' on'\"#"))
    assert(errs.exists(_.contains("no matching overload")), errs)
  }

  test("a value no expression on the node reads fails the build") {
    val errs = errorsOf(button("Stue", "#\"string(lights_on)\"#"))
    assert(
      errs.exists(e =>
        e.contains("'lights_total'") && e.contains("read by no")
      ),
      errs
    )
  }

  test("a value that would hide a name every expression has fails the build") {
    val body =
      """    ((c.button("Stue", c.view.closePopup())) {
        |      inputs { ["value"] = "x" }
        |    }).secondary(c.expr("value.state"))""".stripMargin
    val errs = errorsOf(body)
    assert(errs.exists(_.contains("would hide the 'value'")), errs)
  }

  // A boolean slot filled as `input` says, beside a second line reading the count
  // so the value is read by something either way.
  private def yesNo(input: String): List[String] =
    errorsOf(
      s"""    ((c.button("Stue", c.view.closePopup())) {
         |      inputs { ["n"] = q.from(lights).where(q.eq(q.stateProp, "on")).count() }
         |      $input
         |    }).secondary(c.expr("string(n)"))""".stripMargin
    )

  private val notBool = "does not produce a bool"

  test("a boolean slot whose CEL is not a bool fails the build") {
    val int = """slotMod.celReading("n")"""
    assert(
      yesNo(
        s"""liveClasses { ["x"] = $int }"""
      )
        .exists(_.contains(notBool))
    )
    assert(yesNo(s"disabled = $int").exists(_.contains(notBool)))
  }

  test("a boolean slot whose Simple shape is text fails the build") {
    val text =
      s"""(simpleMod.attr("friendly_name")) { entityId = "${kitchen.entityId}" }"""
    assert(yesNo(s"disabled = $text").exists(_.contains(notBool)))
  }

  test(
    "a comparison, a boolean match and a condition all fill a boolean slot"
  ) {
    val cmp = """slotMod.celReading("n > 0")"""
    assertEquals(
      yesNo(s"disabled = $cmp").filter(_.contains(notBool)),
      Nil
    )
    val isOn = s"c.isOn(dump.entities.${kitchen.dumpKey})"
    assertEquals(
      yesNo(s"disabled = $isOn").filter(_.contains(notBool)),
      Nil
    )
  }

  // The floor button: tinted while any light is on, disabled while none is.
  private def floorButton(label: String, over: String = "lights"): String =
    s"""    c.button("$label", c.tap.lights.off(dump.entities.${kitchen.dumpKey}))
       |      .secondary(c.expr("string(n) + ' on'"))
       |      .active(q.from($over).where(q.eq(q.stateProp, "on")).any())
       |      .disabled(q.from($over).where(q.eq(q.stateProp, "on")).none())
       |      .inputs(new Mapping { ["n"] = q.from($over).where(q.eq(q.stateProp, "on")).count() })""".stripMargin

  private def classSignals(html: String): List[String] =
    """data-class:fh-active="\$([^"]+)"""".r
      .findAllMatchIn(html)
      .map(_.group(1))
      .toList

  private def disabledSignal(html: String): String =
    """data-attr:disabled="[^"]*\$(_e\._x\.[A-Za-z0-9_]+)""".r
      .findFirstMatchIn(html)
      .map(_.group(1))
      .getOrElse(fail("no condition-backed disabled binding", clues(html)))

  private def leaf(signal: String): String = signal.split('.').last

  // The button's own root, wearing `cls` as a cell class.
  private def buttonWith(cls: String): scala.util.matching.Regex =
    s"""<button class="fh-cell fh-press large\\s+$cls"""".r

  // The bare attribute, as the document form writes it — not `data-attr:disabled`.
  private def staticallyDisabled(html: String): Boolean =
    """<button class="fh-cell fh-press[^"]*"[^>]*\sdisabled[\s>]""".r
      .findFirstIn(html)
      .isDefined

  test("a condition tints and disables a button, and its flip is one frame") {
    withServer(floorButton("Stue")) { ts =>
      for {
        html <- ts.page()
        active = classSignals(html).headOption.getOrElse(
          fail("no class binding", clues(html))
        )
        disabled = disabledSignal(html)
        sent <- ts.sentAfter(ts.change(kitchen.entityId, "off"))
      } yield {
        assert(buttonWith("fh-active").findFirstIn(html).isDefined, clue = html)
        assert(!staticallyDisabled(html), clue = html)
        assert(sent.contains(s"\"${leaf(active)}\":false"), clue = sent)
        assert(sent.contains(s"\"${leaf(disabled)}\":true"), clue = sent)
        assert(!sent.contains("fh-cell"), clue = sent)
      }
    }
  }

  test("two buttons tinted by the same condition share one signal") {
    withServer(floorButton("Stue") + "\n" + floorButton("Gang"))(_.page()).map {
      html =>
        val sigs = classSignals(html)
        assertEquals(sigs.size, 2, clue = html)
        assertEquals(sigs.distinct.size, 1, clue = sigs)
    }
  }

  test("a condition the build settles is no live slot at all") {
    // Nothing to count: `any()` is `false` and `none()` is `true` at build time.
    withServer(floorButton("Tom", over = "List()"))(_.page()).map { html =>
      assertEquals(classSignals(html), Nil, clue = html)
      assert(!buttonWith("fh-active").findFirstIn(html).isDefined, clue = html)
      assert(
        html.contains("<button class=\"fh-cell fh-press large \""),
        clue = html
      )
      assert(staticallyDisabled(html), clue = html)
    }
  }

  test("cellClassWhen takes a condition and an expression over values") {
    val body =
      s"""    c.button("Stue", c.view.closePopup())
         |      .secondary(c.expr("string(n) + ' on'"))
         |      .inputs(new Mapping { ["n"] = q.from(lights).where(q.eq(q.stateProp, "on")).count() })
         |      .cellClassWhen("fh-some", q.from(lights).where(q.eq(q.stateProp, "on")).any())
         |      .cellClassWhen("fh-many", c.expr("n > 1"))""".stripMargin
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sent <- ts.sentAfter(ts.change(living.entityId, "on"))
      } yield {
        assert(buttonWith("fh-some").findFirstIn(html).isDefined, clue = html)
        assert(html.contains("data-class:fh-some="), clue = html)
        assert(html.contains("data-class:fh-many="), clue = html)
        // Two of two on: `fh-many` turns on, `fh-some` was already.
        assert(sent.contains(":true"), clue = sent)
        assert(!sent.contains("fh-cell"), clue = sent)
      }
    }
  }

  private val noneOn =
    """q.from(lights).where(q.eq(q.stateProp, "on")).none()"""

  // The card's own reason, ORed after the tap's in the refusal guard.
  private def conditionSignal(html: String): String =
    """\|\| \$([A-Za-z0-9_.]+) \? '' :""".r
      .findFirstMatchIn(html)
      .map(_.group(1))
      .getOrElse(fail("no second refusal reason", clues(html)))

  test("a disabled tile wears fh-disabled and refuses its tap while it holds") {
    val body =
      s"    c.entityCard(dump.entities.${kitchen.dumpKey}).disabled($noneOn)"
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sig = conditionSignal(html)
        sent <- ts.sentAfter(ts.change(kitchen.entityId, "off"))
      } yield {
        assert(
          s"""data-class:fh-disabled="[^"]*\\$$${sig.replace(".", "\\.")}""".r
            .findFirstIn(html)
            .isDefined,
          clue = html
        )
        assert(
          s"""data-on:click="[^"]*\\$$${sig.replace(".", "\\.")} \\? '' :""".r
            .findFirstIn(html)
            .isDefined,
          clue = html
        )
        assert(sent.contains(s"\"${leaf(sig)}\":true"), clue = sent)
      }
    }
  }

  test("a disabled slider disables its range and guards its commit") {
    val body =
      s"    c.entitySlider(dump.entities.${kitchen.dumpKey}).disabled($noneOn)"
    withServer(body)(_.page()).map { html =>
      val sig = conditionSignal(html).replace(".", "\\.")
      assert(
        // Lazy, not `[^>]*`: the input's own `data-effect` holds a `>`.
        s"""(?s)<input type="range".*?data-attr:disabled="[^"]*\\$$$sig""".r
          .findFirstIn(html)
          .isDefined,
        clue = html
      )
      assert(
        s"""data-on:change="[^"]*\\$$$sig \\? '' :""".r
          .findFirstIn(html)
          .isDefined,
        clue = html
      )
    }
  }

  // The second line and the readout are the slider's head and text nodes, not
  // the slider: values reach them through the slider, which an author sees.
  private def countedSlider(secondary: String, readout: String): String =
    s"""    ((c.entitySlider(dump.entities.${kitchen.dumpKey})
       |      .secondary(c.expr($secondary))
       |      .readout(c.expr($readout)))) {
       |      inputs {
       |        ["lights_on"] = q.from(lights).where(q.eq(q.stateProp, "on")).count()
       |        ["lights_total"] = lights.length
       |      }
       |    }""".stripMargin

  test("a slider's second line and readout read the slider's own values") {
    val body =
      countedSlider(counted, "#\"string(lights_on) + ' lit'\"#")
    withServer(body)(_.page()).map { html =>
      assert(html.contains(">1 / 2 on</span>"), clue = html)
      assert(html.contains(">1 lit</span>"), clue = html)
    }
  }

  test("a value no part of a slider reads fails the build") {
    val errs = errorsOf(
      countedSlider("#\"string(lights_on)\"#", "#\"string(lights_on)\"#")
    )
    assert(
      errs.exists(e =>
        e.contains("'lights_total'") && e.contains("read by no")
      ),
      errs
    )
  }

  private def propertyButton(property: String): String =
    s"""    c.button("Stue", c.view.closePopup())
       |      .secondary(c.expr("string(n) + ' on'"))
       |      .inputs(new Mapping { ["n"] = q.from(lights).where(q.eq(q.stateProp, "on")).count() })
       |      $property""".stripMargin

  test("a cellStyle is inline in the document and moves by one frame") {
    val body =
      propertyButton(
        """.cellStyle("--fh-fill", c.expr("string(n * 50) + '%'"))"""
      )
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sent <- ts.sentAfter(ts.change(living.entityId, "on"))
      } yield {
        assert(
          html.contains(
            """<button class="fh-cell fh-press large " style="--fh-fill:50%""""
          ),
          clue = html
        )
        assert(html.contains("data-style:--fh-fill=\"$"), clue = html)
        assert(sent.contains("\"100%\""), clue = sent)
        assert(!sent.contains("fh-cell"), clue = sent)
      }
    }
  }

  test("a cellStyle takes a Simple reading, on the fast tier") {
    val body = propertyButton(
      s""".cellStyle("--fh-name", (simpleMod.attr("friendly_name")) { entityId = "${kitchen.entityId}" })"""
    )
    withServer(body)(_.page()).map { html =>
      assert(html.contains("""style="--fh-name:Kitchen""""), clue = html)
    }
  }

  test("a cellStyle that reads a bool fails the build") {
    val isOn = propertyButton(
      s""".cellStyle("--fh-on", c.isOn(dump.entities.${kitchen.dumpKey}))"""
    )
    assert(errorsOf(isOn).exists(_.contains("reads a bool")), errorsOf(isOn))
    val cmp = propertyButton(""".cellStyle("--fh-on", c.expr("n > 0"))""")
    assert(errorsOf(cmp).exists(_.contains("reads a bool")), errorsOf(cmp))
  }

  test("a cellStyle must be a custom property") {
    val body = propertyButton(""".cellStyle("color", c.expr("'red'"))""")
    val err =
      scala.util.Try(errorsOf(body)).failed.map(_.getMessage).getOrElse("")
    assert(err.contains("""startsWith("--")"""), clue = err)
  }

  // CEL is a value expression like any other (ADR 0035): a condition takes it.
  private def kitchenIs(cel: String): String =
    s"""c.exprOf(dump.entities.${kitchen.dumpKey}, "$cel")"""

  test("c.iff decides by CEL, and the build refuses a text one") {
    val body =
      s"""    c.iff(${kitchenIs("value.state == 'on'")})
         |      .then(c.title("lit")).`else`(c.title("dark"))""".stripMargin
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sent <- ts.sentAfter(ts.change(kitchen.entityId, "off"))
      } yield {
        assert(html.contains("lit"), clue = html)
        assert(sent.contains("dark"), clue = sent)
      }
    }.map { _ =>
      val errs = errorsOf(
        s"""    c.iff(${kitchenIs("value.state")}).then(c.title("x"))"""
      )
      assert(errs.exists(_.contains("is chosen by a text")), errs)
    }
  }

  private def ordered(by: String): String =
    s"""    q.from(lights).orderBy($by)
       |      .render((e) -> c.title("t-" + e.entity_id)).build()""".stripMargin

  test("a set's where and orderBy take CEL, read per member") {
    val where =
      s"""    q.from(lights).where(c.expr("value.state == 'on'"))
         |      .render((e) -> c.title("t-" + e.entity_id)).build()""".stripMargin
    val onFirst = ordered("""q.asc(c.expr("value.state == 'on'"))""")
    val onLast = ordered("""q.desc(c.expr("value.state == 'on'"))""")
    def order(html: String) =
      html.indexOf(s"t-${kitchen.entityId}") < html.indexOf(
        s"t-${living.entityId}"
      )
    for {
      _ <- withServer(where) { ts =>
        for {
          html <- ts.page()
          sent <- ts.sentAfter(ts.change(living.entityId, "on"))
        } yield {
          assert(html.contains(s"t-${kitchen.entityId}"), clue = html)
          assert(!html.contains(s"t-${living.entityId}"), clue = html)
          assert(sent.contains(s"t-${living.entityId}"), clue = sent)
        }
      }
      first <- withServer(onFirst)(_.page())
      last <- withServer(onLast)(_.page())
    } yield {
      assert(order(first), clue = first)
      assert(!order(last), clue = last)
    }
  }

  test("an input may itself be CEL") {
    val body =
      s"""    ((c.button("Stue", c.view.closePopup())) {
         |      inputs { ["s"] = ${kitchenIs("value.state")} }
         |    }).secondary(c.expr("string(s) + '!'"))""".stripMargin
    withServer(body) { ts =>
      for {
        html <- ts.page()
        sent <- ts.sentAfter(ts.change(kitchen.entityId, "off"))
      } yield {
        assert(html.contains(">on!</span>"), clue = html)
        assert(sent.contains("off!"), clue = sent)
      }
    }
  }
}
