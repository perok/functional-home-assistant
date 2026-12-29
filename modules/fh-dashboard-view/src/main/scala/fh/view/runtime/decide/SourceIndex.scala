package fh.view.runtime.decide

import cats.Monoid
import fh.view.runtime.homeassistant.Watched
import fh.view.runtime.render.Renderer
import fh.view.model.{EntityRead, Ix, NodeId, SetId, SlotKey}

import scala.jdk.CollectionConverters.*

/** What a slot moves when a key it reads changes; its kind picks the patch
  * (architecture §0a, 7).
  */
private[runtime] enum Out:
  /** A slot in its card's HTML: the card is morphed. */
  case Html

  /** A signal slot: its signal goes in the frame, named at the pull from the
    * card's plan, since a member's names are its candidate's.
    */
  case Signal(slot: SlotKey)

  /** A set's or a pick's nodes slot, hosted at `gid`, filled
    * ([[Patches.resume]]).
    */
  case Nodes(gid: NodeId)

  /** Member `n` of the set hosted at `gid`, placed or left. */
  case Member(gid: NodeId, n: Int)

/** Where a card sits, which decides whether a session shows it. */
private[runtime] enum Place:
  /** In the tree, static or in a case: shown as its container is. */
  case Tree(container: Ix, card: NodeId)

  /** In `candidate`'s member of `set`, while it is present in `clause`, and a
    * card in a case below the member while that case is shown.
    */
  case Member(set: SetId, clause: Int, candidate: String, card: NodeId)

  /** The same in every member of `set` in `clause`: the card at `at` in each
    * member's subtree ([[Member.subtree]]'s order). One entry whatever the
    * set's size, checked against the members present at the pull.
    */
  case Members(set: SetId, clause: Int, at: Int)

/** One slot reading a key, and where its card sits. */
private[runtime] final case class Reader(at: Place, out: Out)

/** Everything a key reaches; an entity's field readers and its whole readers
  * are two parts of one answer, joined with a reader held by both once.
  */
private[runtime] final case class Readers(all: List[Reader]):
  def ++(o: Readers): Readers =
    if (o.all.isEmpty) this
    else if (all.isEmpty) o
    else Readers((all ++ o.all).distinct)

private[runtime] object Readers:
  val empty: Readers = Readers(Nil)

  def one(at: Place, out: Out): Readers = Readers(List(Reader(at, out)))

  given Monoid[Readers] = Monoid.instance(empty, _ ++ _)

/** The pull's index: key -> the slots reading it, with where their cards sit.
  */
private[runtime] type SourceIndex = KeyIndex[Readers]

private[runtime] object SourceIndex:
  val empty: SourceIndex = KeyIndex.empty

  def of(parts: Iterable[(SourceKey, Readers)]): SourceIndex =
    KeyIndex.of(parts)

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

  // A key of no entity names nothing narrower: looked up as it is.
  private val others: Map[SourceKey, A] =
    byKey.filter((k, _) =>
      k match
        case _: SourceKey.Entity | _: SourceKey.Field => false
        case _                                        => true
    )

  /** `null` when nothing reads `key`, so a miss allocates nothing. */
  def readersOrNull(key: SourceKey): A | Null = key match
    case SourceKey.Entity(id) =>
      val e = entities.get(id)
      if (e == null) null else e.all
    case SourceKey.Field(id, f) =>
      val e = entities.get(id)
      if (e == null) null
      else
        val r = e.fields.get(f)
        if (r == null) e.whole else r
    case k => others.getOrElse(k, null)

  def reads(key: SourceKey): Boolean = readersOrNull(key) != null

  /** The attributes read by name, by entity, beside whatever reads it whole. */
  def attributes: Map[String, Set[String]] =
    entities.asScala.iterator
      .map((id, e) =>
        id -> e.fields.keySet.asScala.collect { case Field.Attr(n) => n }.toSet
      )
      .filter(_._2.nonEmpty)
      .toMap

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

/** What each slot of a card reads, as the key it is indexed under and the
  * output it moves. A slot bound to a variable's own signals (`chosenSignal`)
  * is the browser's, and one read once at render is never followed.
  */
private[runtime] object SlotReads:

  def of(
      c: fh.view.model.Ready.Component,
      varKey: String => Option[VarKey],
      fetchKey: fh.view.model.FetchTemplate => fh.view.fetch.FetchKey
  ): List[(SourceKey, Out)] =
    c.slots.toList.flatMap { (k, s) =>
      val b = s.bound
      val followed = s.chosenSignal.isEmpty && (s.fetch.isDefined ||
        (s.reads == fh.view.model.Reads.Live && s.constant.isEmpty))
      if (!followed) Nil
      else {
        val out =
          if (Renderer.isSignalSlot(s)) Out.Signal(k) else Out.Html
        def keys(
            fields: List[EntityRead],
            vars: List[String],
            asks: List[fh.view.model.FetchTemplate]
        ): List[SourceKey] =
          fields.distinct.map(SourceKey.of) ++
            (vars ++ asks.flatMap(_.variables)).distinct
              .flatMap(varKey)
              .map(SourceKey.Var(_)) ++
            asks.map(f => SourceKey.Fetch(fetchKey(f)))
        // Through its `valueWhile`'s own key, logged only when it changed,
        // never through the keys only that reads.
        // An aggregate the step holds is reached the same way.
        (keys(
          b.ownFields ++ s.moved.flatMap(_.toOption),
          b.readVariables,
          s.movedByFetch
        ) ++ s.moved
          .flatMap(_.left.toOption)
          .distinct
          .map(SourceKey.Aggregate(_)) ++
          s.gate.map(g => SourceKey.Gate(g.number))).map(_ -> out)
      }
    }.distinct

  /** The variables a slot reads through its `valueWhile` alone, which wake
    * nothing ([[of]]) but are read all the same: a write to one is checked
    * against the card ([[VarGraph.readersOf]]).
    */
  def viaGate(
      c: fh.view.model.Ready.Component,
      varKey: String => Option[VarKey],
      fetchKey: fh.view.model.FetchTemplate => fh.view.fetch.FetchKey
  ): List[(SourceKey, Out)] = {
    val _ = fetchKey
    c.slots.toList.flatMap { (k, s) =>
      val out = if (Renderer.isSignalSlot(s)) Out.Signal(k) else Out.Html
      s.bound.valueWhile.toList
        .flatMap(w =>
          (w.variables ++ w.fetches.map(_.fetch).distinct.flatMap(_.variables))
            .flatMap(varKey)
        )
        .distinct
        .map(v => SourceKey.Var(v) -> out)
    }.distinct
  }
