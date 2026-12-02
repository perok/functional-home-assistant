package fh.view.runtime

import fh.view.model.{Ix, NodeId, SetId}

/** What a source can be asked about. Fields and fetches join it when they are
  * sources of their own.
  */
enum SourceKey derives CanEqual:
  case Entity(id: String)
  case Var(key: VarKey)

/** What reads one source, a field per kind of derivation; each keeps its own
  * meaning and order, and none stands in for another.
  *
  * @param components
  *   per container, the static nodes binding it.
  * @param gates
  *   the `valueWhile`s decided over it or reading it.
  * @param dirtiedSets
  *   the sets whose decision it dirties.
  * @param dirtiedMembers
  *   the member decisions it dirties.
  * @param readingSets
  *   the sets whose members' nodes can read it, in any clause.
  * @param statePicks
  *   the picks over state it decides.
  * @param viewerPicks
  *   the picks per viewer it decides.
  * @param varReaders
  *   the nodes reading a variable.
  * @param varHosts
  *   the hosts a write to a variable moves.
  */
private[runtime] final case class Readers(
    components: Map[Ix, Set[NodeId]] = Map.empty,
    gates: Set[String] = Set.empty,
    dirtiedSets: List[SetId] = Nil,
    dirtiedMembers: Set[NodeId] = Set.empty,
    readingSets: List[SetId] = Nil,
    statePicks: List[NodeId] = Nil,
    viewerPicks: List[NodeId] = Nil,
    varReaders: List[NodeId] = Nil,
    varHosts: List[NodeId] = Nil
) derives CanEqual:

  /** Each field is filled by one graph, so this only joins the parts. */
  def ++(o: Readers): Readers =
    Readers(
      components ++ o.components,
      gates ++ o.gates,
      dirtiedSets ++ o.dirtiedSets,
      dirtiedMembers ++ o.dirtiedMembers,
      readingSets ++ o.readingSets,
      statePicks ++ o.statePicks,
      viewerPicks ++ o.viewerPicks,
      varReaders ++ o.varReaders,
      varHosts ++ o.varHosts
    )

private[runtime] object Readers:
  val empty: Readers = Readers()

/** Source key -> everything derived from it, built once per renderer and static
  * as the dashboard is: no presence, visibility or session is in it, so each
  * reader narrows what it finds.
  */
private[runtime] final class SourceIndex(byKey: Map[SourceKey, Readers]):

  // Every changed entity is looked up, and most miss. Keyed by a
  // `SourceKey.Entity`, each lookup allocated a key (+2.6 KB on an idle frame);
  // an immutable HashMap's miss walking its trie cost +0.9 µs over this one.
  // Never written after this.
  private val entities: java.util.HashMap[String, Readers] =
    val m = java.util.HashMap[String, Readers]()
    byKey.foreach {
      case (SourceKey.Entity(id), r) => val _ = m.put(id, r)
      case _                         => ()
    }
    m
  private val variables: Map[VarKey, Readers] =
    byKey.collect { case (SourceKey.Var(k), r) => k -> r }

  def apply(key: SourceKey): Readers = key match
    case SourceKey.Entity(id) => entity(id)
    case SourceKey.Var(k)     => variable(k)

  def entity(id: String): Readers = entities.getOrDefault(id, Readers.empty)

  /** `null` when nothing reads `id`, so a miss allocates nothing. */
  def entityOrNull(id: String): Readers | Null = entities.get(id)

  def reads(key: SourceKey): Boolean = key match
    case SourceKey.Entity(id) => entities.containsKey(id)
    case SourceKey.Var(k)     => variables.contains(k)

  def variable(key: VarKey): Readers = variables.getOrElse(key, Readers.empty)

  def all: Iterable[Readers] = byKey.values

private[runtime] object SourceIndex:

  val empty: SourceIndex = SourceIndex(Map.empty)

  /** Parts for the same key are joined in the order given. */
  def of(parts: Iterable[(SourceKey, Readers)]): SourceIndex =
    SourceIndex(parts.groupMapReduce(_._1)(_._2)(_ ++ _))

  /** One graph's facts about entities, each as the `Readers` that holds it. */
  def entities[A](by: Map[String, A])(
      held: A => Readers
  ): List[(SourceKey, Readers)] =
    by.toList.map((id, a) => SourceKey.Entity(id) -> held(a))
