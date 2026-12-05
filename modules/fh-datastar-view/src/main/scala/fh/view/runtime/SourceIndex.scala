package fh.view.runtime

import cats.Monoid
import fh.view.model.{EntityRead, Ix, NodeId, Part, SetId}

import scala.jdk.CollectionConverters.*

/** What of an entity a source key names: its state, or one attribute. */
enum Field derives CanEqual:
  case State
  case Attr(name: String)

/** What a source can be asked about. An [[Entity]] key means the entity as a
  * whole moved (it appeared or was removed), which every reader of it hears; a
  * [[Field]] key means one field did, which that field's readers and the
  * entity's whole readers hear. Fetches join it when they are sources of their
  * own.
  */
enum SourceKey derives CanEqual:
  case Entity(id: String)
  case Field(id: String, field: fh.view.runtime.Field)
  case Var(key: VarKey)

object SourceKey:

  /** The key a read is indexed under: a field where the build knows it, the
    * entity where it does not.
    */
  def of(read: EntityRead): SourceKey = read match
    case (id, Part.State)      => Field(id, fh.view.runtime.Field.State)
    case (id, Part.Attr(name)) => Field(id, fh.view.runtime.Field.Attr(name))
    case (id, Part.Whole)      => Entity(id)

/** What a pull reaches from one source, a field per kind of reader; each keeps
  * its own meaning and order, and none stands in for another.
  *
  * @param components
  *   per container, the static nodes binding it.
  * @param dirtiedSets
  *   the sets whose presence or order it moves.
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
    dirtiedSets: List[SetId] = Nil,
    readingSets: List[SetId] = Nil,
    statePicks: List[NodeId] = Nil,
    viewerPicks: List[NodeId] = Nil,
    varReaders: List[NodeId] = Nil,
    varHosts: List[NodeId] = Nil
) derives CanEqual:

  /** Joins the parts, a reader held by both once: an entity's field readers and
    * its whole readers are two parts of one answer.
    */
  def ++(o: Readers): Readers =
    Readers(
      components.foldLeft(o.components) { case (acc, (c, ids)) =>
        acc.updated(c, acc.get(c).fold(ids)(_ ++ ids))
      },
      joined(dirtiedSets, o.dirtiedSets),
      joined(readingSets, o.readingSets),
      joined(statePicks, o.statePicks),
      joined(viewerPicks, o.viewerPicks),
      joined(varReaders, o.varReaders),
      joined(varHosts, o.varHosts)
    )

  private def joined[A](a: List[A], b: List[A]): List[A] =
    if (b.isEmpty) a else if (a.isEmpty) b else (a ++ b).distinct

private[runtime] object Readers:
  val empty: Readers = Readers()

  given Monoid[Readers] = Monoid.instance(empty, _ ++ _)

/** The pull's index: what each key reaches on a screen. */
private[runtime] type SourceIndex = KeyIndex[Readers]

private[runtime] object SourceIndex:
  val empty: SourceIndex = KeyIndex.empty

  def of(parts: Iterable[(SourceKey, Readers)]): SourceIndex =
    KeyIndex.of(parts)

  /** One graph's facts about entity reads, each as the `Readers` that holds it.
    */
  def reads[A](by: Map[EntityRead, A])(
      held: A => Readers
  ): List[(SourceKey, Readers)] = KeyIndex.reads(by)(held)

/** Source key -> what is derived from it, built once per renderer and static as
  * the dashboard is: no presence, visibility or session is in it, so each
  * reader narrows what it finds. The pull reads one ([[SourceIndex]]), the
  * decision cache another (what a key makes stale, [[Decided]]).
  *
  * A lookup is one map get, so what a key answers is joined here, once:
  * `Field(id, f)` answers `f`'s entry with `id`'s whole entry, and `Entity(id)`
  * every entry of `id`. An entry is reachable from every field it can read; a
  * field nothing reads answers the whole entry, or nothing.
  */
private[runtime] final class KeyIndex[A <: AnyRef](byKey: Map[SourceKey, A])(
    using m: Monoid[A]
):

  private final class OfEntity(
      val all: A,
      val whole: A | Null,
      val fields: java.util.HashMap[Field, A]
  )

  // Every changed key is looked up, and most miss. Keyed by a `SourceKey`, each
  // lookup allocated a key (+2.6 KB on an idle frame); an immutable HashMap's
  // miss walking its trie cost +0.9 µs over this one. The id is the one get, and
  // a field key's own object is allocated once, by the store. Never written
  // after this.
  private val entities: java.util.HashMap[String, OfEntity] =
    val fieldsOf: Map[String, Map[Field, A]] =
      byKey.toList
        .collect { case (SourceKey.Field(id, f), r) => id -> (f -> r) }
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.toMap)
        .toMap
    val ids = fieldsOf.keySet ++ byKey.keysIterator.collect {
      case SourceKey.Entity(id) => id
    }
    val e = java.util.HashMap[String, OfEntity]()
    ids.foreach { id =>
      val whole = byKey.get(SourceKey.Entity(id))
      val own = fieldsOf.getOrElse(id, Map.empty)
      val fields = java.util.HashMap[Field, A]()
      own.foreach((f, r) => fields.put(f, whole.fold(r)(m.combine(r, _))))
      val all =
        own.valuesIterator.foldLeft(whole.getOrElse(m.empty))(m.combine)
      e.put(id, OfEntity(all, whole.orNull, fields))
    }
    e

  private val variables: Map[VarKey, A] =
    byKey.collect { case (SourceKey.Var(k), r) => k -> r }

  /** `null` when nothing reads `key`, so a miss allocates nothing. */
  def readersOrNull(key: SourceKey): A | Null = key match
    case SourceKey.Entity(id)   => entityOrNull(id)
    case SourceKey.Field(id, f) =>
      val e = entities.get(id)
      if (e == null) null
      else
        val r = e.fields.get(f)
        if (r == null) e.whole else r
    case SourceKey.Var(k) => variables.getOrElse(k, null)

  /** Everything that reads any of `id`. */
  def entity(id: String): A =
    val r = entityOrNull(id)
    if (r == null) m.empty else r.nn

  /** [[entity]], `null` when nothing reads `id`. */
  def entityOrNull(id: String): A | Null =
    val e = entities.get(id)
    if (e == null) null else e.all

  def reads(key: SourceKey): Boolean = readersOrNull(key) != null

  def variable(key: VarKey): A = variables.getOrElse(key, m.empty)

  def all: Iterable[A] = byKey.values

  /** What the store compares to log only what this index reads. */
  lazy val watched: Watched = Watched(
    entities.asScala.iterator.map { (id, e) =>
      id ->
        (if (e.whole != null) Watched.Of.All
         else Watched.Of.Fields(e.fields.keySet.asScala.toSet))
    }.toMap
  )

private[runtime] object KeyIndex:

  def empty[A <: AnyRef: Monoid]: KeyIndex[A] = KeyIndex(Map.empty)

  /** Parts for the same key are joined in the order given. */
  def of[A <: AnyRef](parts: Iterable[(SourceKey, A)])(using
      m: Monoid[A]
  ): KeyIndex[A] =
    KeyIndex(parts.groupMapReduce(_._1)(_._2)(m.combine))

  /** One graph's facts about entity reads, each as the entry that holds it. */
  def reads[A, R](by: Map[EntityRead, A])(held: A => R): List[(SourceKey, R)] =
    by.toList.map((read, a) => SourceKey.of(read) -> held(a))
