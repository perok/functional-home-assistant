package fh.view.runtime

import org.jsoup.Jsoup

import scala.jdk.CollectionConverters.*

import fh.view.runtime.decide.Viewing
import fh.view.runtime.homeassistant.EntityState
import fh.view.runtime.render.Renderer
import fh.view.model.{Dashboard, Ix, NodeId}
import fh.view.testkit.{FixtureEntries, PklFixture}

/** The index against what the runtime does with the same dashboard: every id a
  * render writes is the index's, and every container `PickGraph` answers is the
  * one the index records.
  */
class TreeIndexSuite extends munit.FunSuite {

  private val starter = FixtureEntries.Entry(
    "starter",
    fh.view.build.AddonBootstrap.starterSite
  )

  // A set in a member, and an If in a member.
  private val nested = PklFixture.snippet(
    """card = (c.column) { children {
      |  q.from(List(dump.entities.light_kitchen, dump.entities.light_living_room))
      |    .render((e) -> (c.column) { children {
      |      q.from(List(dump.entities.light_kitchen, dump.entities.light_living_room))
      |        .where(q.eq(q.stateProp, "on")).render((f) -> t.dot(f.entity_id)).build()
      |      c.iff(q.entity(dump.entities.light_kitchen).stateIs("on")).then(t.label("on"))
      |    } })
      |    .build()
      |} }
      |""".stripMargin
  )

  private val dashboards
      : List[(String, () => Dashboard, Map[String, EntityState])] =
    ("nested", () => nested, Map.empty[String, EntityState]) ::
      (
        "starter",
        () => PklFixture.buildSiteDashboard("home", starter.source),
        Map.empty
      ) ::
      FixtureEntries.all.map(e =>
        (
          e.slug,
          () => PklFixture.buildDashboard(e.slug, e.source, e.dump),
          e.entities.map(x => x.entityId -> x.toEntityState).toMap
        )
      )

  private def cellIds(html: String): Set[NodeId] =
    Jsoup
      .parse(html)
      .select(".fh-cell[id]")
      .eachAttr("id")
      .asScala
      .map(NodeId.derived)
      .toSet

  dashboards.foreach { (slug, build, states) =>
    test(s"the index has every id a render writes, in its container: $slug") {
      val d = build()
      val r =
        Renderer(
          d.validated.fold(errs => fail(errs.mkString), identity)
        )
      val shared = RenderGoldenSuite.declaredViewer(r, states)
      val v = Viewing(RenderGoldenSuite.answers(r, d, shared, Nil))
      val rendered: Set[NodeId] =
        cellIds(r.renderBodyTraced(shared, v).html) ++
          d.picks.toList
            .flatMap((gid, p) => p.cases.indices.map(gid -> _))
            .flatMap((gid, i) => r.renderCaseTraced(gid, i, shared, v))
            .flatMap((_, t) => cellIds(t.html))
      val byId: Map[NodeId, List[Ix]] = d.index.all.toList.groupBy(d.index.id)
      assertEquals(rendered -- byId.keySet, Set.empty[NodeId])
      // A container is the page's root or a pick's case.
      val containers: Set[Ix] =
        Set(d.index.root) ++
          d.picks.values.flatMap(_.cases).flatMap(d.index.ixsOf)
      val wrong = byId.toList.flatMap { (id, ixs) =>
        ixs.filterNot(ix => containers(d.index.container(ix))).map(id -> _)
      }
      assertEquals(wrong, Nil)
    }
  }

  test("a node's subtree is the range its children recurse to") {
    val i = nested.index
    def below(ix: Ix): Set[Ix] = i.children(ix).toSet.flatMap(c => below(c) + c)
    i.all.foreach { ix =>
      assertEquals(
        i.all.filter(o => o != ix && i.contains(ix, o)).toSet,
        below(ix)
      )
    }
  }
}
