package fh.view.build

import fh.view.history.HistoryProvider
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fh.view.testkit.{HouseFixture, PklWorkspace, TestLog}

/** The places in a refused site's message: from Pkl itself and from our own
  * checks, so a Pkl that words its errors differently shows here.
  */
class BuildErrorSuite extends munit.FunSuite {

  /** `card` is on line 5 of the entry; `helper` is the module `mine`, in
    * `file`.
    */
  private def refused(
      card: String,
      helper: String = "",
      file: String = "mine.pkl"
  ): BuildError = {
    val ws = os.temp.dir()
    val _ = PklWorkspace.bootstrap(ws, PklWorkspace.dumpOf(HouseFixture.all))
    os.write(
      ws / file,
      s"""import "@fh-dashboard/components.pkl" as c
         |$helper
         |""".stripMargin
    )
    os.write.over(
      ws / Site.EntryFile,
      s"""amends "@fh-dashboard/site.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |import "$file" as mine
         |card = $card
         |""".stripMargin
    )
    DashboardBuild
      .evalSite(
        ws,
        providers = List(HistoryProvider),
        log = TestLog.log,
        minifier = Minifier.none
      )
      .flatMap((site, _) =>
        IO.fromOption(site.islands.collectFirst { case (_, Left(why)) => why })(
          AssertionError("the site compiles")
        )
      )
      .handleError(Site.messageOf)
      .map(BuildError.of(_, ws))
      .unsafeRunSync()
  }

  private def marked(place: BuildError.Place): Option[String] =
    place.quote.map(q => q.text.slice(q.from, q.from + q.length))

  test("what Pkl refuses is placed where its carets stand") {
    val places =
      refused("(c.column) {\n  children {\n    c.lable(\"x\")\n  }\n}").places
    assertEquals(places.map(p => (p.file, p.line)), List("site.pkl" -> 7))
    assertEquals(places.flatMap(marked), List("c.lable(\"x\")"))
    assert(
      places.head.message.startsWith("Cannot find method `lable`"),
      clue = places
    )
    // What to try instead, and none of the frames.
    assert(places.head.message.contains("Did you mean"), clue = places)
    assert(!places.head.message.contains(" | "), clue = places)
  }

  test("what the library refuses is placed at the author's line, in its file") {
    val places = refused(
      "mine.wide",
      "wide = c.label(\"x\").columns(99)"
    ).places
    assertEquals(places.map(p => (p.file, p.line)), List("mine.pkl" -> 2))
  }

  test("a file is found whatever it is called") {
    List("førsteetasje.pkl", "my hall.pkl", "50% (a).pkl").foreach { file =>
      val places = refused("mine.wide", "wide = c.nope(1)", file).places
      assertEquals(places.map(p => (p.file, p.line)), List(file -> 2))
    }
  }

  test("what our own checks refuse is placed by its text") {
    val places =
      refused(
        "c.entityCard(dump.entities.light_kitchen).label(c.expr(\"value.state +\"))"
      ).places
    assertEquals(
      places.map(p => (p.file, p.line, p.quote)),
      List(("site.pkl", 5, None))
    )
    assert(!places.head.message.contains("site.pkl"), clue = places)
  }

  test("a message that names no line has no place, and is whole") {
    val error = BuildError.of("the site's `inside` does not decode", os.root)
    assertEquals(
      error,
      BuildError("the site's `inside` does not decode", Nil)
    )
  }
}
