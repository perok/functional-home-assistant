package fh.view.model

import munit.FunSuite

/** Which islands a path shows: a pure walk over which stands in which. */
class SitePathsSuite extends FunSuite {
  import SitePaths.*

  private def path(keys: String*) = PagePath(keys.toList)

  /** `upstairs` opens on its bedroom; `garden` shows nothing of its own accord;
    * `bath` stands in both under different keys.
    */
  private val house = SitePaths(
    Map(
      Site -> Hole(
        Map("home" -> "home", "upstairs" -> "upstairs", "garden" -> "garden"),
        Some("home")
      ),
      "upstairs" -> Hole(
        Map("bedroom" -> "bedroom", "bath" -> "bath"),
        Some("bedroom")
      ),
      "garden" -> Hole(Map("spa" -> "bath", "shed" -> "shed"), None),
      "shed" -> Hole(Map("tools" -> "tools"), Some("tools"))
    )
  )

  private val served = Set(
    "home",
    "upstairs",
    "garden",
    "bedroom",
    "bath",
    "shed",
    "tools"
  )

  private def shown(p: PagePath, in: SitePaths = house.of(served)) =
    in.at(p).map(at => at.path.text -> at.islands.toList)

  test("a path shows the islands it names, and the defaults below them") {
    assertEquals(shown(path()), Some("home" -> List("home")))
    assertEquals(
      shown(path("upstairs")),
      Some("upstairs/bedroom" -> List("upstairs", "bedroom"))
    )
    assertEquals(
      shown(path("upstairs", "bath")),
      Some("upstairs/bath" -> List("upstairs", "bath"))
    )
    assertEquals(
      shown(path("garden", "shed")),
      Some("garden/shed/tools" -> List("garden", "shed", "tools"))
    )
  }

  test("a hole without a default shows nothing until its path is taken") {
    assertEquals(shown(path("garden")), Some("garden" -> List("garden")))
  }

  test("a path names nothing where a key is not in the hole it reaches") {
    assertEquals(shown(path("nope")), None)
    assertEquals(shown(path("upstairs", "spa")), None)
    // An island that holds none.
    assertEquals(shown(path("home", "bedroom")), None)
  }

  test("every path is listed, and each page once") {
    val paths = house.of(served)
    assertEquals(
      paths.all.map(_._1.url),
      List(
        "",
        "d/garden",
        "d/garden/shed",
        "d/garden/shed/tools",
        "d/garden/spa",
        "d/home",
        "d/upstairs",
        "d/upstairs/bath",
        "d/upstairs/bedroom"
      )
    )
    assertEquals(paths.pages.size, 6)
    assertEquals(
      paths.pages.filter(_.islands.exists(_ == "bath")).map(_.path.text),
      List("garden/spa", "upstairs/bath")
    )
  }

  test("what is served and stands nowhere is among the site's own") {
    val paths = house.of(served + "pushed")
    assertEquals(shown(path("pushed"), paths), Some("pushed" -> List("pushed")))
    assertEquals(shown(path("bedroom"), paths), None)
  }

  test("what is no longer served is on no path, and what it held stays") {
    val paths = house.of(served - "shed")
    assertEquals(shown(path("garden", "shed"), paths), None)
    assertEquals(shown(path("tools"), paths), Some("tools" -> List("tools")))
  }

  private def home(preferred: Option[String], names: String*) =
    flat(preferred).of(names.toSet).at(PagePath.default).map(_.path.text)

  test("the site's default wins; one it does not serve gives way") {
    assertEquals(home(Some("b"), "b", "dashboard"), Some("b"))
    assertEquals(home(Some("nope"), "a", "b"), Some("a"))
  }

  test("without a default: the one named dashboard, else the first") {
    assertEquals(home(None, "a", "dashboard", "c"), Some("dashboard"))
    assertEquals(home(None, "b", "a"), Some("a"))
    assertEquals(home(None), None)
  }

  test("a URL is a path of whole keys below d/") {
    assertEquals(PagePath.of(""), Some(PagePath.default))
    assertEquals(PagePath.of("d/a/b"), Some(path("a", "b")))
    List("a", "d/", "d", "d//a", "d/a/").foreach(u =>
      assertEquals(PagePath.of(u), None, clue = u)
    )
  }
}
