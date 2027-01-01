package fh.view.runtime

import fh.view.history.HistoryProvider
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import fh.view.build.{CardPlaces, DashboardBuild, Minifier, PklDump, Site}
import fh.view.model.LayoutNode
import fh.view.runtime.session.LiveSite
import fh.view.testkit.{FixtureEntries, HouseFixture, PklWorkspace, TestLog}
import fs2.concurrent.SignallingRef

/** The line of the author's that made each card on a page. Pkl offers it
  * nowhere, so this is also what fails when an upgrade of it changes what
  * `CardPlaces` reads.
  */
class CardPlacesSuite extends munit.FunSuite {

  private def workspace(files: (String, String)*): os.Path = {
    val ws = os.temp.dir()
    val extras = FixtureEntries.all
      .flatMap(_.extras)
      .distinctBy(_.entityId)
      .filterNot(e => HouseFixture.all.exists(_.entityId == e.entityId))
    val _ = PklWorkspace.bootstrap(
      ws,
      PklDump.render(HouseFixture.dumpWith(extras*))
    )
    files.foreach((name, text) => os.write.over(ws / name, text))
    ws
  }

  private def siteOf(islands: String): String =
    s"""amends "@fh-dashboard/site.pkl"
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-dashboard/query.pkl" as q
       |import "@fh-home/dump.pkl" as dump
       |import "cards.pkl"
       |local named = c.title("named").fullWidth()
       |card = (c.islands) { islands {
       |$islands
       |} }
       |""".stripMargin

  /** Each card with a text of its own on the island `slug`, by that text, and
    * the line it is said to come from.
    */
  private def linesOf(
      ws: os.Path,
      slug: String,
      pushed: Option[String] = None
  ): Map[String, String] =
    placesOf(ws, slug, pushed).view
      .mapValues(_.fold("nowhere")(p => s"${p.file}: ${p.text}"))
      .toMap

  private def placesOf(
      ws: os.Path,
      slug: String,
      pushed: Option[String] = None
  ): Map[String, Option[CardPlaces.Place]] = {
    val ask = for {
      (site, evaluated) <- DashboardBuild.evalSite(
        ws,
        providers = List(HistoryProvider),
        log = TestLog.log,
        minifier = Minifier.none
      )
      _ = assertEquals(site.islands.collect { case (_, Left(e)) => e }, Nil)
      islands = site.islands.collect { case (name, Right(v)) => name -> v }
      states <- islands.traverse((name, v) =>
        SignallingRef[IO].of(LiveSite.stateOf(Right(v))).map(name -> _)
      )
      live <- LiveSite.of(
        states.toMap,
        Map.empty,
        site.paths,
        Some(site.defaults),
        evaluated.places
      )
      _ <- pushed.traverse_(live.forgetPlaces)
      index = islands.toMap.apply(slug).dashboard.index
      lines <- index.all.toList
        .flatMap(ix => textOf(index.node(ix)).map(_ -> index.id(ix)))
        .traverse((text, id) =>
          live
            .placeOf(slug, id)
            .map(p => text -> p.map(_._2))
        )
    } yield lines.toMap
    ask.unsafeRunSync()
  }

  private def textOf(n: LayoutNode.Component): Option[String] =
    n.valueSlots.get("label").flatMap(_.literal)

  test("a card leads to the line that made it") {
    val ws = workspace(
      "cards.pkl" ->
        """import "@fh-dashboard/components.pkl" as c
          |/// Not its line.
          |imported = c.title("imported")
          |function made(t: String) = c.title(t)
          |""".stripMargin,
      "away.pkl" ->
        """amends "@fh-dashboard/entry.pkl"
          |import "@fh-dashboard/components.pkl" as c
          |card = c.title("away")
          |""".stripMargin,
      Site.EntryFile -> siteOf(
        """  ["home"] { card = c.column(new {
          |    named
          |    cards.imported
          |    // Not its line.
          |    cards.made("made")
          |    for (t in List("one", "two")) {
          |      c.title(t)
          |    }
          |    (c.title("options")) {
          |      align = "center"
          |    }
          |    c.iff(dump.entities.light_kitchen.state.eq("on"))
          |      .then(c.title("then"))
          |      .`else`(c.title("else"))
          |    c.grid(new {
          |      c.title("inner")
          |    })
          |    q.from(dump.lights.all).render((l) -> c.title("member")).build()
          |  }) }
          |  ["away"] = import("away.pkl")
          |  ["away-too"] = import("away.pkl")""".stripMargin
      )
    )
    assertEquals(
      linesOf(ws, "home"),
      Map(
        "named" -> "site.pkl: local named = c.title(\"named\").fullWidth()",
        "imported" -> "cards.pkl: imported = c.title(\"imported\")",
        "made" -> "site.pkl: cards.made(\"made\")",
        "one" -> "site.pkl: c.title(t)",
        "two" -> "site.pkl: c.title(t)",
        "options" -> "site.pkl: (c.title(\"options\")) {",
        "then" ->
          "site.pkl: c.iff(dump.entities.light_kitchen.state.eq(\"on\"))",
        "else" ->
          "site.pkl: c.iff(dump.entities.light_kitchen.state.eq(\"on\"))",
        "inner" -> "site.pkl: c.title(\"inner\")",
        "member" ->
          "site.pkl: q.from(dump.lights.all).render((l) -> c.title(\"member\")).build()"
      )
    )
    assertEquals(
      linesOf(ws, "away"),
      Map("away" -> "away.pkl: card = c.title(\"away\")")
    )
    assertEquals(
      linesOf(ws, "away", pushed = Some("away")),
      Map("away" -> "nowhere")
    )
    assertEquals(
      linesOf(ws, "away-too", pushed = Some("away")),
      Map("away" -> "away.pkl: card = c.title(\"away\")")
    )
  }

  test("a card in a list of the author's knows which item of it it is") {
    val ws = workspace(
      "cards.pkl" ->
        """import "@fh-dashboard/components.pkl" as c
          |both = c.title("both")
          |more = new Listing { c.title("spread") }
          |""".stripMargin,
      Site.EntryFile -> siteOf(
        """  ["home"] { card = c.column(new {
          |    named
          |    c.title("plain"); (c.title("options")) { align = "center" }
          |    c.row(new { c.title("inner").fullWidth() })
          |    c.iff(dump.entities.light_kitchen.state.eq("on"))
          |      .then(c.title("then"))
          |    cards.both
          |    c.row(new { cards.both })
          |    ...cards.more
          |    ...List(c.title("made"))
          |    c.title("over").end(new { c.title("placed") }).fullWidth()
          |    c.title("head").end(c.title("alone"))
          |  }) }
          |  ["single"] { card = c.title("single") }""".stripMargin
      )
    )
    def items(slug: String): Map[String, Option[String]] =
      placesOf(ws, slug).view
        .mapValues(_.flatMap(_.item).map { at =>
          val line = os.read.lines(ws / at.file)(at.line - 1)
          s"${at.file}: ${line.drop(at.column - 1)}"
        })
        .toMap
    assertEquals(
      items("home"),
      Map(
        "named" -> Some("site.pkl: named"),
        "plain" -> Some(
          "site.pkl: c.title(\"plain\"); (c.title(\"options\")) { align = \"center\" }"
        ),
        "options" -> Some(
          "site.pkl: (c.title(\"options\")) { align = \"center\" }"
        ),
        "inner" -> Some("site.pkl: c.title(\"inner\").fullWidth() })"),
        "then" -> Some(
          "site.pkl: c.iff(dump.entities.light_kitchen.state.eq(\"on\"))"
        ),
        "both" -> None,
        "spread" -> Some("cards.pkl: c.title(\"spread\") }"),
        "made" -> None,
        "over" -> Some(
          "site.pkl: c.title(\"over\").end(new { c.title(\"placed\") }).fullWidth()"
        ),
        "placed" -> Some("site.pkl: c.title(\"placed\") }).fullWidth()"),
        // In no list, so the card it is in.
        "head" -> Some("site.pkl: c.title(\"head\").end(c.title(\"alone\"))"),
        "alone" -> Some("site.pkl: c.title(\"head\").end(c.title(\"alone\"))")
      )
    )
    assertEquals(items("single"), Map("single" -> None))
  }

  test("every card is in the JSON where its place is looked up") {
    val entries = FixtureEntries.wired
    val ws = workspace(
      List(
        "cards.pkl" -> "",
        Site.EntryFile -> siteOf(
          entries.indices
            .map(i => s"""  ["e$i"] = import("e$i.pkl")""")
            .mkString("\n")
        )
      ) ++ entries.zipWithIndex.map((e, i) => s"e$i.pkl" -> e.source)*
    )
    val (site, evaluated) = DashboardBuild
      .evalSite(
        ws,
        providers = List(HistoryProvider),
        log = TestLog.log,
        minifier = Minifier.none
      )
      .unsafeRunSync()
    val cards = for {
      case (slug, Right(v)) <- site.islands
      index = v.dashboard.index
      ix <- index.all
    } yield {
      val at = Site.IslandsKey :: slug :: index.wirePath(ix)
      val there = at.foldLeft(Option(evaluated.value))((json, name) =>
        json.flatMap(j =>
          j.asArray.fold(j.hcursor.downField(name).focus)(_.lift(name.toInt))
        )
      )
      (
        at.mkString("/"),
        index.node(ix).card,
        there.flatMap(_.hcursor.get[String]("card").toOption)
      )
    }
    assertEquals(
      cards.filterNot((_, card, found) => found.contains(card)).take(5),
      Nil
    )
    assert(cards.sizeIs > 500, clue = cards.size)
  }
}
