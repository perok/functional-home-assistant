package fh.view.runtime.editor

import cats.effect.IO
import cats.syntax.all.*
import fh.view.build.PklDraft
import fh.view.build.edit.CardCatalogue
import fh.view.testkit.HouseFixture
import io.circe.Json
import munit.CatsEffectSuite

/** What the editor offers to add, read off the library, a file of the author's
  * and the home.
  */
class CardCatalogueSuite extends CatsEffectSuite {

  private val own =
    """import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/hass.pkl" as hass
      |import "@fh-dashboard/core/editor.pkl" as editor
      |/// Two lines
      |/// of it.
      |@editor.InEditor { title = "A light and its name" }
      |function both(l: hass.LightEntity, size: "s"|"m"): List<c.LayoutNode> = List(c.title(size), c.toggle(l))
      |function either(e: hass.LightEntity|hass.SwitchEntity|String): c.LayoutNode = c.title("x")
      |function untyped(l: hass.LightEntity) = c.toggle(l)
      |function wide(on: Boolean): c.LayoutNode = c.title("x")
      |function unasked(f: Duration): c.LayoutNode = c.title("x")
      |""".stripMargin

  private def catalogue(more: PklDraft.Sources): IO[Json] =
    DraftFixture.workspace.use(ws =>
      IO.blocking {
        val pkl = PklDraft(ws.dir)
        try CardCatalogue.of(pkl, PklDraft.sourcesOf(ws.dir) ++ more)
        finally pkl.close()
      }.flatMap(_.leftMap(new Exception(_)).liftTo[IO])
    )

  private def card(all: Json, name: String): Option[Json] =
    all.hcursor
      .get[List[Json]]("cards")
      .toOption
      .get
      .find(_.hcursor.get[String]("name").contains(name))

  /** What it takes that cannot be asked for; `None` where it is no function. */
  private def unasked(card: Option[Json]): Option[List[String]] =
    card.get.hcursor
      .get[Option[List[Json]]]("takes")
      .toOption
      .get
      .map(
        _.map(_.hcursor)
          .filter(_.downField("input").focus.forall(_.isNull))
          .map(_.get[String]("name").toOption.get)
      )

  private def kinds(card: Option[Json]): List[(String, List[String])] =
    card.get.hcursor
      .get[List[Json]]("takes")
      .toOption
      .get
      .map(_.hcursor.downField("input"))
      .map(i =>
        (
          i.get[String]("kind").toOption.get,
          i.get[List[String]]("of").getOrElse(Nil)
        )
      )

  private def titleOf(card: Json): Option[String] =
    card.hcursor.get[Option[String]]("title").toOption.get

  /** What can be called on it, each with what it takes. */
  private def options(all: Json, name: String): Map[String, List[String]] =
    all.hcursor
      .downField("options")
      .get[List[Json]](
        card(all, name).get.hcursor.get[String]("options").toOption.get
      )
      .toOption
      .get
      .map(o =>
        o.hcursor.get[String]("name").toOption.get -> kinds(Some(o)).map(_._1)
      )
      .toMap

  test("the library's cards, each with what it takes") {
    catalogue(Map.empty).map { all =>
      assertEquals(kinds(card(all, "row")), List("cards" -> Nil))
      assertEquals(kinds(card(all, "icon")), List("icon" -> Nil))
      assertEquals(kinds(card(all, "title")), List("text" -> Nil))
      assertEquals(
        kinds(card(all, "button")),
        List("text" -> Nil, "tap" -> Nil)
      )
      assertEquals(
        kinds(card(all, "gauge")),
        List("entity" -> List("Entity"), "number" -> Nil, "number" -> Nil)
      )
      assertEquals(
        kinds(card(all, "progress")),
        List("entity" -> List("SensorEntity"))
      )
      assertEquals(
        kinds(card(all, "domain.climate.thermostat")),
        List("entity" -> List("ClimateEntity"))
      )
      assertEquals(unasked(card(all, "iff")), Some(List("p")))
      assertEquals(unasked(card(all, "chooser")), Some(List("s")))
      // Amended, not called.
      assertEquals(unasked(card(all, "tabs")), None)
      // They return no card.
      List(
        "expr",
        "variable",
        "domain.climate.tint",
        "tap.toggle",
        "row.columns"
      )
        .foreach(n => assertEquals(card(all, n), None))
      val light = all.hcursor
        .get[List[Json]]("entities")
        .toOption
        .get
        .find(
          _.hcursor
            .get[String]("id")
            .contains(HouseFixture.kitchenLight.entityId)
        )
        .get
      val overflow = all.hcursor
        .downField("options")
        .get[List[Json]](
          card(all, "title").get.hcursor.get[String]("options").toOption.get
        )
        .toOption
        .get
        .find(_.hcursor.get[String]("name").contains("textOverflow"))
        .get
        .hcursor
        .downField("takes")
        .downN(0)
        .downField("input")
      // The property's words, then the function's.
      assert(
        all.hcursor
          .downField("options")
          .get[List[Json]](
            card(all, "button").get.hcursor
              .get[String]("options")
              .toOption
              .get
          )
          .toOption
          .get
          .flatMap(_.hcursor.get[String]("doc").toOption)
          .exists(d =>
            d.startsWith("The button's height") && d.contains(".size(")
          )
      )
      assertEquals(
        overflow.get[List[String]]("choices"),
        Right(List("wrap", "clip", "scroll"))
      )
      assert(
        overflow.get[String]("doc").exists(_.contains("`scroll` slides")),
        clue = overflow.focus
      )
      assertEquals(
        light.hcursor.get[String]("key"),
        Right(HouseFixture.kitchenLight.dumpKey)
      )
      assert(
        light.hcursor
          .get[List[String]]("classes")
          .exists(_.contains("LightEntity")),
        clue = light
      )
    }
  }

  test("each card of the library that can be added is called something") {
    catalogue(Map.empty).map { all =>
      val addable = all.hcursor
        .get[List[Json]]("cards")
        .toOption
        .get
        .filter(c => unasked(Some(c)).contains(Nil))
      val (titled, not) = addable.partition(titleOf(_).isDefined)
      assertEquals(not.map(_.hcursor.get[String]("name").toOption.get), Nil)
      val titles = titled.flatMap(titleOf)
      assertEquals(titles.diff(titles.distinct), Nil)
    }
  }

  test("what can be called on a card, as far as it can be asked for") {
    val classes =
      """import "@fh-dashboard/components.pkl" as c
        |import "@fh-dashboard/core/node.pkl" as node
        |class Mine extends node.Node {
        |  card = "mine"
        |  /// How loud.
        |  function loud(n: Number): this = this
        |}
        |function mine(): Mine = new {}
        |function plain(): c.LayoutNode = c.title("x")
        |""".stripMargin
    catalogue(Map("own.pkl" -> classes)).map { all =>
      val button = options(all, "button")
      assertEquals(button("icon"), List("icon"))
      assertEquals(button("size"), List("choice"))
      assertEquals(button("vertical"), Nil)
      assertEquals(button("tapAction"), List("tap"))
      // Every card's.
      assertEquals(button("columns"), List("number"))
      // A place takes a tap as well as cards.
      assertEquals(options(all, "toggle")("end"), List("tap"))
      // A condition, and what makes another card of it.
      assertEquals(button.get("disabled"), None)
      assertEquals(options(all, "iff").get("then"), None)
      assertEquals(options(all, "mine")("loud"), List("number"))
      assertEquals(options(all, "mine")("fullWidth"), Nil)
      assertEquals(options(all, "plain").get("loud"), None)
      assertEquals(options(all, "plain")("fullWidth"), Nil)
    }
  }

  private def taps(all: Json): Map[String, List[(String, List[String])]] =
    all.hcursor
      .get[List[Json]]("taps")
      .toOption
      .get
      .map(t => t.hcursor.get[String]("name").toOption.get -> kinds(Some(t)))
      .toMap

  test("what a tap can do, each with what it takes") {
    val mine =
      """import "@fh-dashboard/core/tap.pkl" as tap
        |import "@fh-dashboard/hass.pkl" as hass
        |function dim(l: hass.LightEntity, to: Number): tap.Call = tap.toggle(l)
        |function other(f: Duration): tap.TapAction = tap.navigate("home")
        |function asked(p: tap.PagePath, then: tap.Press): tap.TapAction = then
        |""".stripMargin
    catalogue(Map("own.pkl" -> mine)).map { all =>
      val light = "entity" -> List("LightEntity")
      val lock = "entity" -> List("LockEntity")
      // `call`, `run`, `popup` and the colour wheel take what only text can say,
      // and `tap.default` is `tap`.
      assertEquals(
        taps(all),
        Map(
          "tap" -> List("entity" -> List("Entity")),
          "tap.toggle" -> List("entity" -> List("Entity")),
          "tap.activate" -> List(
            "entity" -> List(
              "SceneEntity",
              "ScriptEntity",
              "ButtonEntity",
              "InputButtonEntity"
            )
          ),
          "tap.lights.on" -> List(light),
          "tap.lights.off" -> List(light),
          "tap.lights.toggle" -> List(light),
          "tap.locks.lock" -> List(lock),
          "tap.locks.unlock" -> List(lock),
          "tap.locks.openDoor" -> List(lock),
          "tap.moreInfo" -> List("entity" -> List("Entity")),
          "tap.navigate" -> List("page" -> Nil),
          "tap.link" -> List("text" -> Nil),
          "tap.confirmPopup" -> List("text" -> Nil, "tap" -> List("Press")),
          "tap.closePopup" -> Nil,
          // The author's own, whatever it is called.
          "dim" -> List(light, "number" -> Nil),
          "asked" -> List("page" -> Nil, "tap" -> List("Press"))
        )
      )
    }
  }

  test("an author's function is one where it says it returns cards") {
    catalogue(Map("own.pkl" -> own)).map { all =>
      val both = card(all, "both")
      assertEquals(
        kinds(both),
        List("entity" -> List("LightEntity"), "choice" -> Nil)
      )
      assertEquals(both.get.hcursor.get[String]("from"), Right("own.pkl"))
      assertEquals(titleOf(both.get), Some("A light and its name"))
      assertEquals(titleOf(card(all, "either").get), None)
      assertEquals(both.get.hcursor.get[Boolean]("several"), Right(true))
      assertEquals(
        both.get.hcursor.get[String]("doc"),
        Right("Two lines\nof it.")
      )
      assertEquals(
        kinds(card(all, "either")),
        List("entity" -> List("LightEntity", "SwitchEntity"))
      )
      assertEquals(card(all, "untyped"), None)
      assertEquals(kinds(card(all, "wide")), List("switch" -> Nil))
      assertEquals(unasked(card(all, "unasked")), Some(List("f")))
    }
  }

  test("a type is asked for by what it is, and not by what it is called") {
    val named =
      """import "@fh-dashboard/components.pkl" as c
        |class Area {}
        |class Floor {}
        |class TapAction {}
        |function others(a: Area, f: Floor, t: TapAction, i: c.Icon): c.LayoutNode = c.title("x")
        |""".stripMargin
    catalogue(Map("own.pkl" -> named)).map(all =>
      assertEquals(unasked(card(all, "others")), Some(List("a", "f", "t", "i")))
    )
  }

  test("a file that does not compile takes no other's away") {
    catalogue(
      Map("broken.pkl" -> "function f(: c.X = 1", "own.pkl" -> own)
    ).map { all =>
      assert(card(all, "both").isDefined)
      assert(card(all, "title").isDefined)
    }
  }

  test("only what it is made of makes it another: no page is") {
    DraftFixture.workspace.use(ws =>
      IO.blocking {
        val all = PklDraft.sourcesOf(ws.dir)
        def key(more: (String, String)*) =
          CardCatalogue.key(ws.dir, all ++ more)
        val before = key()
        assertEquals(key("home.pkl" -> DraftFixture.island("other")), before)
        assertEquals(key("site.pkl" -> DraftFixture.site("other")), before)
        assertNotEquals(key("own.pkl" -> own), before)
        assertNotEquals(key("own.pkl" -> own), key("own.pkl" -> s"$own\n"))
        // What a refreshed dump, or another library, is resolved to.
        os.write.append(ws.dir / "PklProject.deps.json", "\n")
        assertNotEquals(key(), before)
      }
    )
  }
}
