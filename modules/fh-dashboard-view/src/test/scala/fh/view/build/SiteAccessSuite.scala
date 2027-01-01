package fh.view.build

import fh.view.history.HistoryProvider
import fh.view.testkit.{DumpOnTimeout, TestLog}

import cats.effect.IO
import fh.view.model.Access
import fh.view.testkit.PklWorkspace

/** Where a dashboard's access rule comes from (issue #89): the dashboard's own,
  * else the site's, folded only by the build (ADR 0021 kept precedence out of
  * Pkl). A fold dropping the site default serves an admin-only site to anyone
  * with a login. Through the real entrypoint, so `site.pkl` and `entry.pkl` are
  * pinned to emit the field.
  */
class SiteAccessSuite extends DumpOnTimeout {

  private def decodeSite(siteBody: String): IO[Map[String, Access]] = {
    val tmp = os.temp.dir()
    val _ = PklWorkspace.bootstrap(tmp)
    os.write.over(
      tmp / Site.EntryFile,
      s"""amends "@fh-dashboard/site.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |
         |$siteBody
         |""".stripMargin
    )
    val result = SourceEval
      .eval(tmp, Site.EntryFile)
      .fold(e => fail(s"site eval failed: $e"), identity)
    Site
      .decode(
        result.value,
        result.imports,
        providers = List(HistoryProvider),
        log = TestLog.log,
        minifier = Minifier.none
      )
      .map(
        _.islands.collect { case (slug, Right(v)) => slug -> v.access }.toMap
      )
  }

  // Parens around the parent: amending anything that is not a `new` expression
  // is a parse error without them.
  private val oneCard =
    """card = (c.grid) { children { new c.SectionTitle { text = "hi" } } }"""

  test("a dashboard that names no rule inherits the site's") {
    decodeSite(
      s"""access = c.access.admin
         |card = (c.islands) { islands {
         |  ["home"] { $oneCard }
         |} }""".stripMargin
    ).map(a => assertEquals(a.get("home"), Some(Access.Admin)))
  }

  test("a dashboard's own rule wins over the site's — the wall tablet") {
    decodeSite(
      s"""access = c.access.admin
         |card = (c.islands) { islands {
         |  ["home"] { $oneCard }
         |  ["wall"] { access = c.access.public; $oneCard }
         |} }""".stripMargin
    ).map { a =>
      assertEquals(a.get("home"), Some(Access.Admin))
      assertEquals(a.get("wall"), Some(Access.Public))
    }
  }

  test("a site that names no rule falls back to the restrictive default") {
    decodeSite(s"""card = (c.islands) { islands { ["home"] { $oneCard } } }""")
      .map(a => assertEquals(a.get("home"), Some(Access.default)))
  }

  /** The failure that matters is the OPEN one, so it gets its own case: a
    * setting nobody can read must not turn an admin-only site into a public
    * one.
    */
  test("an unreadable site rule is treated as the default, not as public") {
    decodeSite(
      s"""access { rule { kind = "not-a-rule" } }
         |card = (c.islands) { islands { ["home"] { $oneCard } } }""".stripMargin
    ).map(a => assertEquals(a.get("home"), Some(Access.default)))
  }
}
