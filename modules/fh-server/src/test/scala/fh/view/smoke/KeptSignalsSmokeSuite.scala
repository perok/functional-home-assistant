package fh.view.smoke

import cats.effect.IO
import com.microsoft.playwright.Page
import fh.view.runtime.TestServer
import fh.view.testkit.{FakeConfig, HouseFixture}
import io.circe.Json

/** What a control keeps in the browser starts with the control: a slider that
  * comes back stands where its light is now, wherever it was gone to.
  */
class KeptSignalsSmokeSuite extends SmokeSuite {

  private def light(name: String, brightness: Int, state: String = "on") =
    HouseFixture.kitchenLight.copy(
      entityId = s"light.$name",
      state = state,
      attributes = HouseFixture.kitchenLight.attributes ++ Map(
        "friendly_name" -> Json.fromString(name),
        "brightness" -> Json.fromInt(brightness)
      )
    )

  private def entry(cards: String) =
    s"""amends "@fh-dashboard/entry.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |access = c.access.public
       |card = (c.column) { children { $cards } }
       |""".stripMargin

  private def served(config: FakeConfig = FakeConfig()) =
    TestServer.servedWorkspace(
      "home",
      entry("""
      (c.tabs) { tabs { ["One"] { c.entitySlider(dump.entities.light_tabbed) c.button("Lamp", c.tap.toggle(dump.entities.light_tabbed)) } ["Two"] { c.title("Second") } } }
      c.button("Open", c.view.popup("p", new c.Column { children { c.entitySlider(dump.entities.light_popped) c.button("Shut", c.view.closePopup()) } }))
      q.from(List(dump.entities.light_member)).where(q.eq(q.stateProp, "on")).render((l) -> c.entitySlider(l)).build()
      c.button("Leave", c.view.navigate("away"))
    """),
      light("other", 100) :: List("tabbed", "popped", "member").map(
        light(_, 180)
      ),
      config,
      others = List(
        "away" -> entry(
          """(c.tabs) { tabs { ["One"] { c.entitySlider(dump.entities.light_other) } } } c.button("Return", c.view.navigate("home"))"""
        )
      )
    )

  private def press(page: Page, text: String): IO[Unit] = IO.blocking(
    page
      .getByText(text, new Page.GetByTextOptions().setExact(true))
      .first
      .click()
  )

  /** The thumbs of the sliders whose node's id contains `node`. */
  private def thumbs(page: Page, node: String): IO[String] = IO.blocking(
    page
      .evaluate(
        "n => [...document.querySelectorAll('input[type=range]')].filter(i => i.closest('[id]').id.includes(n)).map(i => i.value).join()",
        node
      )
      .toString
  )

  /** `leave` takes the slider away, and `back` brings it, at 60. */
  private def comesBack(where: String, node: String)(
      leave: (Page, TestServer) => IO[Unit],
      back: (Page, TestServer) => IO[Unit]
  ): Unit =
    test(s"a slider back $where stands where its light is now") {
      withPageOn(served()) { (page, ts) =>
        for {
          conn <- IO.blocking(
            page.evaluate("() => sessionStorage.getItem('fh.conn')").toString
          )
          _ <- ts.awaitPageStream(conn)
          _ <- leave(page, ts)
          _ <- eventually(thumbs(page, node))(_ != "180")
          _ <- back(page, ts)
          now <- eventually(thumbs(page, node))(_ != "")
        } yield assertEquals(now, "60")
      }
    }

  comesBack("in a tab", "c_0_panel")(
    (page, _) => press(page, "Two"),
    (page, ts) => ts.record(light("tabbed", 60)) *> press(page, "One")
  )

  comesBack("in a popup", "p_0")(
    (page, _) => press(page, "Open") *> press(page, "Shut"),
    (page, ts) => ts.record(light("popped", 60)) *> press(page, "Open")
  )

  comesBack("in a list", "light_member")(
    (_, ts) => ts.record(light("member", 180, "off")),
    (_, ts) => ts.record(light("member", 60))
  )

  // The page between has a slider of its own where this one stood.
  comesBack("on a page", "c_0_panel")(
    (page, _) =>
      press(page, "Leave") *>
        eventually(thumbs(page, "c_0_panel"))(_ == "100").void,
    (page, ts) =>
      ts.record(light("tabbed", 60)) *> press(page, "Return") *>
        IO.blocking(page.getByText("Leave").waitFor())
  )

  test("a control's error is gone when it comes back") {
    withPageOn(served(FakeConfig(failCalls = true))) { (page, ts) =>
      val failed = IO.blocking(page.locator(".fh-error").count())
      for {
        conn <- IO.blocking(
          page.evaluate("() => sessionStorage.getItem('fh.conn')").toString
        )
        _ <- ts.awaitPageStream(conn)
        _ <- press(page, "Lamp")
        _ <- eventually(failed)(_ > 0)
        _ <- press(page, "Two")
        _ <- eventually(failed)(_ == 0)
        _ <- press(page, "One")
        _ <- IO.blocking(page.getByText("Lamp").waitFor())
        again <- failed
      } yield assertEquals(again, 0)
    }
  }
}
