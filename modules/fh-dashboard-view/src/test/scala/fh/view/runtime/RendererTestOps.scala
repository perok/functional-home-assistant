package fh.view.runtime

import org.jsoup.Jsoup
import scala.jdk.CollectionConverters.*
import fh.view.runtime.decide.{
  SessionDecisions,
  Shared,
  SourceKey,
  VarKey,
  Viewer,
  Viewing
}
import fh.view.runtime.homeassistant.{
  EntityState,
  Frame,
  StateChange,
  StoreState
}
import fh.view.runtime.render.{
  ByteValues,
  PageHead,
  Renderer,
  Sink,
  SiteFiles,
  VarEnv
}
import fh.view.model.{Ix, NodeId, Ready}
import fh.view.fetch.FetchSnapshot

/** A standalone [[Shared]] for a suite outside the package, which cannot name
  * the type.
  */
def sharedOf(states: Map[String, EntityState]) = Shared.of(states)

/** The head of a page of `r` where nothing else is served. */
private[view] def headOf(r: Renderer): PageHead =
  PageHead(r, SiteFiles.empty.over(List(r)), identity)

/** The stylesheet and the script that page links. */
private[view] def linkedOf(r: Renderer): (String, String) = {
  val files = SiteFiles.empty.over(List(r))
  val pair = headOf(r).site
  def of(url: String) =
    files.content(url.stripPrefix("assets/")).getOrElse(sys.error(url))
  (of(pair.css), of(pair.js))
}

/** The values of a viewer who has chosen `value` of `name` at the node
  * `declarer`, over the declared ones; for a suite outside the package.
  */
def choosing(
    r: Renderer,
    declarer: String,
    name: String,
    value: String
): VarEnv =
  r.vars.env(Map(VarKey(fh.view.model.NodeId.derived(declarer), name) -> value))

/** A session's step holding no decisions yet: a test's one-off viewer. */
def viewerOf(env: VarEnv): Viewer =
  new Viewer(env, SessionDecisions.none)

extension (s: Shared)
  /** Read as a session holding `env`'s values and no decisions yet: a test's
    * one-off viewer, where production's comes from its session
    * ([[Renderer.viewer]]).
    */
  def viewing(env: VarEnv): Shared =
    s.viewing(viewerOf(env))

/** [[sharedOf]], read as a viewer holding `env`'s values. */
def viewedOf(states: Map[String, EntityState], env: VarEnv) =
  Shared.of(states).viewing(env)

/** A frame whose state logs `keys` at its own version, as the store writes one:
  * a decision is reused at a later version unless its log names a key it reads.
  */
private[runtime] def loggedFrame(
    changes: List[StateChange],
    state: StoreState,
    keys: List[SourceKey]
): Frame =
  Frame(changes, state.copy(log = state.log.written(keys, state.version)), keys)

/** For a run over a dashboard whose decisions read no fetch. */
val noDecisionFetches: Set[fh.view.model.SlotRead] => cats.effect.IO[
  FetchSnapshot
] = reads =>
  cats.effect.IO.raiseError(AssertionError(s"a decision asked for $reads"))

/** The render entry points returning a `String`, outside [[Renderer]] since no
  * production caller uses them. They wrap the production walk but buffer where
  * a page open streams; `SinkStreamingSuite` pins the two sinks to the same
  * bytes and trace.
  */
private[runtime] object RendererTestOps {

  extension (r: Renderer) {

    /** Without the page shell and without the theme: the root a repaint morphs.
      * `vars` are the viewer's values, the declared ones unless given: they
      * decide a pick over a variable and what a node reading one outside a pick
      * shows.
      */
    def renderBody(
        states: Map[String, EntityState],
        vars: VarEnv = r.vars.env(Map.empty)
    ): String =
      r.renderBodyTraced(
        Shared.of(states).viewing(vars),
        Viewing(FetchSnapshot.of(Map.empty, vars))
      ).html

    def renderPage(
        states: Map[String, EntityState],
        vars: VarEnv = r.vars.env(Map.empty)
    ): String = r.renderPageTraced(states, vars).html

    /** The nodes of `html` with a rendering of their own: what a morph can
      * target.
      */
    def ownNodes(html: String, shared: Shared): Set[NodeId] =
      Jsoup
        .parse(html)
        .select("[id]")
        .eachAttr("id")
        .asScala
        .map(NodeId.derived)
        .filter(r.nodeAt(_, shared).exists { case c: Ready.Component =>
          !r.validated.dashboard.cards(c.card).isStructure
        })
        .toSet

    /** Where the node a suite names by id sits in the tree: the one node, not a
      * member's clause.
      */
    def ixOf(id: NodeId): Ix = r.index.ixsOf(id) match
      case List(only) => only
      case other      => throw AssertionError(s"'$id' is not one node: $other")

    /** What decides a node's patch bytes: its place and its byte-slot values,
      * which alone cannot tell two clauses of one member apart. `None` for
      * structure, which has no patch form.
      */
    def keyOf(
        id: NodeId,
        shared: Shared,
        fragments: FetchSnapshot
    ): Option[(Ix, ByteValues)] =
      r.nodeAt(id, shared).collect {
        case c: Ready.Component if r.ownRenderingOf(c) =>
          (c.ix, r.valuesOf(r.planOf(id, c, shared), shared, fragments))
      }

    /** The whole document into a buffer. */
    def renderPageTraced(
        states: Map[String, EntityState],
        vars: VarEnv = r.vars.env(Map.empty)
    ): r.Traced = {
      val out = Sink.buffer(r.pageBytesHint)
      val _ = r.renderPageInto(
        out,
        Shared.of(states).viewing(vars),
        Viewing(FetchSnapshot.empty)
      )
      r.Traced(out.result, Nil)
    }
  }
}
