package fh.view.runtime.homeassistant

import api.homeassistant.ws.domain.EntitiesEvent
import cats.effect.IO
import cats.effect.kernel.Ref
import fh.view.runtime.decide.{Cel, Field, SourceKey, SourceLog}
import fh.view.fetch.{FetchKey, FetchRequest}
import fh.view.model.Gives
import dev.cel.common.exceptions.CelAttributeNotFoundException
import dev.cel.common.types.{CelType, MapType, SimpleType}
import dev.cel.common.values.{CelValue, SelectableValue}
import fs2.{Chunk, Stream}
import fs2.concurrent.{SignallingRef, Topic}
import io.circe.Json

import java.time.Instant
import java.util.Optional

case class EntityState(
    entityId: String,
    state: String,
    attributes: Map[String, Json],
    // So a reconnect's full set cannot clobber a fresher delta. `None` falls
    // back to value dedup.
    lastUpdated: Option[Instant] = None
) {

  val domain: String = entityId.takeWhile(_ != '.')

  val unavailable: Boolean = EntityState.unavailableStates(state)

  /** What CEL reads as `value.attr`: each attribute converted when first read,
    * so a light's `effect_list` costs nothing to a card reading `brightness`.
    *
    * A CEL value, because cel-java (0.16 too) converts a plain `java.util.Map`
    * by walking every attribute whenever `value.attr` is read: as a plain map,
    * lazy or eager, `RenderBench.cel` measured 632 -> 1,000+ µs and
    * `resumeSignalsLight` 57 -> 94+ µs. `CelValue` is `@Internal`; should an
    * upgrade break it, a plain map is the fallback, at that cost.
    * `TransformsSuite` pins that it reads as a plain map does.
    */
  lazy val javaAttributes: java.util.Map[Object, Object] =
    EntityState.LazyAttrs(attributes)

  /** One attribute as [[javaAttributes]] holds it, `null` when absent. */
  def attribute(name: String): Any = javaAttributes.get(name)

  /** CEL's `fh.Entity`, held here so an evaluation builds no struct. */
  lazy val celValue: Object = new Cel.EntityValue(this)
}

object EntityState {

  /** The words of an entity with no value to read: HA's own two, and what a
    * sensor's integration sends for a number it does not have (Python's
    * spelling, and that of a JVM or JavaScript behind MQTT).
    */
  val unavailableStates: Set[String] = Set("unavailable", "unknown") ++
    Set("nan", "inf", "-inf", "NaN", "Infinity", "-Infinity")

  // HA's compressed feed sends epoch seconds as a float.
  def fromEpoch(seconds: Double): Instant =
    Instant.ofEpochMilli(math.round(seconds * 1000d))
  def fromEpoch(seconds: Option[Double]): Option[Instant] =
    seconds.map(fromEpoch)

  /** Not newer counts as stale, which is what drops a reconnect's resent set.
    */
  def stale(next: EntityState, prev: EntityState): Boolean =
    (next.lastUpdated, prev.lastUpdated) match {
      case (Some(n), Some(o)) => !n.isAfter(o)
      case _                  => false
    }

  def sameContent(a: EntityState, b: EntityState): Boolean =
    a.state == b.state && a.attributes == b.attributes

  private[runtime] def toJavaObject(
      attrs: Map[String, Json]
  ): java.util.Map[Object, Object] = {
    val m = new java.util.LinkedHashMap[Object, Object](attrs.size)
    // Null dropped, so `'k' in attr` is false; a kept null makes CEL's index
    // throw.
    attrs.foreach {
      case (k, v) if !v.isNull => { m.put(k, toJava(v)); () }
      case _                   => ()
    }
    m
  }

  private val dynMap: CelType = MapType.create(SimpleType.DYN, SimpleType.DYN)

  /** CEL's map, built as cel-java's `MutableMapValue` is (a `CelValue`, so
    * passed through unconverted) but without its copy, so an attribute is
    * converted when first read. A null attribute is absent, as in
    * [[toJavaObject]].
    */
  private[runtime] final class LazyAttrs(attrs: Map[String, Json])
      extends CelValue
      with SelectableValue[Object]
      with java.util.Map[Object, Object] {
    // Every value is kept, strings too: converting one allocates (circe's
    // `fold`), and a page reads a state many times (`RenderBench.page`). Not a
    // `ConcurrentHashMap`, which doubled a fresh state's first read
    // (`RenderBench.conditionAttr`); a racing write may drop an entry, which
    // costs a conversion.
    @volatile private var read: Map[String, Object] = Map.empty
    // Only a walk of the whole map builds it.
    private lazy val whole = toJavaObject(attrs)

    def get(key: Object | Null): Object | Null = key match
      case k: String =>
        val got = read.getOrElse(k, null)
        if (got != null) got
        else
          attrs.get(k) match
            case Some(j) if !j.isNull =>
              val v = toJava(j)
              if (v != null) read = read.updated(k, v)
              v
            case _ => null
      case _ => null

    def containsKey(key: Object | Null): Boolean = key match
      case k: String => attrs.get(k).exists(!_.isNull)
      case _         => false

    def size(): Int = attrs.count(!_._2.isNull)
    def isEmpty(): Boolean = size() == 0
    def containsValue(v: Object | Null): Boolean = whole.containsValue(v)
    def keySet(): java.util.Set[Object] = whole.keySet()
    def values(): java.util.Collection[Object] = whole.values()
    def entrySet(): java.util.Set[java.util.Map.Entry[Object, Object]] =
      whole.entrySet()
    def put(k: Object, v: Object): Object =
      throw UnsupportedOperationException()
    def remove(k: Object | Null): Object = throw UnsupportedOperationException()
    def putAll(m: java.util.Map[? <: Object, ? <: Object]): Unit =
      throw UnsupportedOperationException()
    def clear(): Unit = throw UnsupportedOperationException()
    override def equals(o: Any): Boolean = whole.equals(o)
    override def hashCode(): Int = whole.hashCode()

    def select(field: Object): Object =
      get(field) match
        case null =>
          throw CelAttributeNotFoundException.forMissingMapKey(field.toString)
        case v: Object => v
    def find(field: Object): Optional[? <: Object] =
      Optional.ofNullable(get(field))

    def value(): Object = this
    def isZeroValue(): Boolean = isEmpty()
    def celType(): CelType = dynMap
  }

  private def toJava(j: Json): Object | Null =
    j.fold[Object | Null](
      null,
      b => java.lang.Boolean.valueOf(b),
      n =>
        n.toLong.fold(java.lang.Double.valueOf(n.toDouble))(
          java.lang.Long.valueOf
        ),
      s => s,
      arr => {
        val l = new java.util.ArrayList[Object | Null](arr.size)
        arr.foreach(x => l.add(toJava(x)))
        l
      },
      obj => {
        val m = new java.util.LinkedHashMap[String, Object | Null]()
        obj.toIterable.foreach { case (k, v) => m.put(k, toJava(v)) }
        m
      }
    )
}

/** One applied state change. A removal is one too, so whatever read the entity
  * moves before the registry watcher's rebuild lands.
  */
enum StateChange {
  def entityId: String

  case Moved(
      entityId: String,
      previous: Option[EntityState],
      current: EntityState
  )
  case Removed(entityId: String, previous: EntityState)
}

/** One version and the changes that made it. `keys` are exactly what the store
  * logged at that version: the step's dirty set from them stands in for the
  * log's (`Decided.advance`), so a key logged and not listed would be missed.
  */
private[runtime] final case class Frame(
    changes: List[StateChange],
    state: StoreState,
    keys: List[SourceKey]
)

/** What the live renderers read, per entity: every field, or some. The store
  * compares only these, so a field nothing reads logs no key.
  */
private[runtime] final case class Watched(byEntity: Map[String, Watched.Of]) {

  def ++(o: Watched): Watched =
    Watched(o.byEntity.foldLeft(byEntity) { case (m, (id, of)) =>
      m.updated(id, m.get(id).fold(of)(_ ++ of))
    })

  /** The entities this reads that `earlier` did not, or not in every field. */
  def beyond(earlier: Watched): List[SourceKey] =
    byEntity.iterator.collect {
      case (id, of) if !earlier.byEntity.get(id).exists(_.covers(of)) =>
        SourceKey.Entity(id)
    }.toList
}

private[runtime] object Watched {
  val none: Watched = Watched(Map.empty)

  def union(all: Iterable[Watched]): Watched = all.foldLeft(none)(_ ++ _)

  enum Of derives CanEqual {
    case All
    case Fields(of: Set[Field])

    def ++(o: Of): Of = (this, o) match
      case (Fields(a), Fields(b)) => Fields(a ++ b)
      case _                      => All

    def covers(o: Of): Boolean = (this, o) match
      case (All, _)               => true
      case (Fields(a), Fields(b)) => b.subsetOf(a)
      case (Fields(_), All)       => false
  }
}

/** How incoming state combines with what is stored: HA's compressed feed sends
  * whole states (`a`), deltas (`c`) and removals (`r`).
  */
private[runtime] enum Ingest(val entityId: String) {
  case Replace(state: EntityState) extends Ingest(state.entityId)
  case Merge(id: String, delta: EntitiesEvent.Delta) extends Ingest(id)
  case Remove(id: String) extends Ingest(id)
}

/** One value, so state, version, log and what is watched cannot be read torn.
  * `version` numbers the shared sources' changes (ADR 0011): a batch that
  * changed anything — one coalesced HA frame — takes the next; a session
  * numbers its own ([[PagePart.own]]). `log` names each watched field a batch
  * moved, at its number. `watching` is what each slug's renderer reads,
  * `watched` their union. `answers`: the latest of each fetch a decision reads
  * that some page shows a reader of ([[StateStore.rolled]]).
  */
private[runtime] case class StoreState(
    entities: Map[String, EntityState],
    version: Long,
    log: SourceLog,
    watching: Map[String, Watched] = Map.empty,
    watched: Watched = Watched.none,
    answers: Map[FetchRequest, HeldAnswer] = Map.empty
)

/** A provider's answer as a decision reads it: a series parsed once however
  * many decisions read it.
  */
private[runtime] final class HeldAnswer(json: String) {
  private lazy val series = Gives.Series.read(json)

  def read(gives: Gives): Object = gives match
    case Gives.Series => series
    case other        => other.read(json)
}

/** All entity state, driven by [[HaFeed]]; each change is published as a
  * [[Frame]] for each dashboard's step ([[Server]]'s `stepFor`). `start` is the
  * number it began at: at it, nothing has changed.
  */
class StateStore private (
    ref: Ref[IO, StoreState],
    topic: Topic[IO, Frame],
    seeded: SignallingRef[IO, Int],
    start: Long
) {

  def snapshot: IO[Map[String, EntityState]] = ref.get.map(_.entities)

  private[runtime] def current: IO[StoreState] = ref.get

  private[runtime] def version: IO[Long] = ref.get.map(_.version)

  /** The current version, then every one after it. Subscribed BEFORE the
    * current one is read: read apart, a version published between the two would
    * be skipped, and a fold over these would carry decisions it dirtied.
    *
    * '''Unbounded, for correctness''': `publish1` blocks on a full subscriber,
    * so one slow dashboard step would stall the feed for every dashboard.
    * Sessions never subscribe here, so a stalled browser cannot.
    */
  private[runtime] def frames: Stream[IO, Frame] =
    Stream.resource(topic.subscribeAwaitUnbounded).flatMap { later =>
      Stream.eval(ref.get).flatMap { now =>
        Stream.bracket(seeded.update(_ + 1))(_ => seeded.update(_ - 1)) >>
          Stream.emit(Frame(Nil, now, Nil)) ++
          later.filter(_.state.version > now.version)
      }
    }

  private[runtime] def applyEntities(frames: Chunk[EntitiesEvent]): IO[Unit] =
    update(frames.asSeq.flatMap(StateStore.ingests))

  private[runtime] def update(next: EntityState): IO[Unit] =
    update(List(Ingest.Replace(next)))

  /** One ref update per batch. An identical content is stored but not
    * published, and a batch with no changes keeps its version, so a reconnect's
    * resent full set costs no version, no publish and no dashboard step. Most
    * of that set never reaches `put`: HA resends the same `last_updated`, which
    * [[EntityState.stale]] drops.
    *
    * A change is stored, versioned and published whatever it moved; only the
    * fields [[watched]] names are compared and logged, so one nothing reads
    * wakes no session. Calls, fetches and first paints read the map, not the
    * log.
    */
  private[runtime] def update(ingests: Iterable[Ingest]): IO[Unit] =
    // Uncancelable: the feed is interrupted on every narrowing and reconnect,
    // and a change stored but not published is lost for good, as the reseed
    // finds it already held. `publish1` cannot block, `frames` being unbounded.
    ref
      .modify { state =>
        val batch = state.version + 1
        val (updated, changes, keys) =
          ingests.foldLeft(
            (state.entities, List.empty[StateChange], List.empty[SourceKey])
          ) { case ((m, changes, keys), ingest) =>
            def put(
                value: EntityState,
                previous: Option[EntityState],
                candidates: Option[Iterable[String]]
            ) =
              if (previous.exists(EntityState.sameContent(_, value)))
                (m.updated(value.entityId, value), changes, keys)
              else
                (
                  m.updated(value.entityId, value),
                  StateChange.Moved(value.entityId, previous, value) ::
                    changes,
                  StateStore.moved(
                    state.watched,
                    previous,
                    value,
                    candidates
                  ) ++
                    keys
                )

            val previous = m.get(ingest.entityId)
            ingest match {
              case Ingest.Remove(id) =>
                previous.fold((m, changes, keys))(p =>
                  (
                    m - id,
                    StateChange.Removed(id, p) :: changes,
                    (if (state.watched.byEntity.contains(id))
                       List(SourceKey.Entity(id))
                     else Nil) ++ keys
                  )
                )

              case Ingest.Replace(value) =>
                if (previous.exists(EntityState.stale(value, _)))
                  (m, changes, keys)
                else put(value, previous, None)

              // Always newer than what we hold.
              case Ingest.Merge(_, delta) =>
                previous.fold((m, changes, keys))(prev =>
                  put(
                    StateStore.merge(prev, delta),
                    previous,
                    Some(StateStore.named(delta))
                  )
                )
            }
          }
        // Still stored: a newer `lastUpdated` is what keeps a stale resend out.
        if (changes.isEmpty) (state.copy(entities = updated), None)
        else {
          val next = state.copy(
            entities = updated,
            version = batch,
            log = state.log.written(keys, batch)
          )
          (next, Some(Frame(changes.reverse, next, keys.distinct)))
        }
      }
      .flatMap(_.fold(IO.unit)(topic.publish1(_).void))
      .uncancelable

  /** A source outside the store moved `keys`: logged at a number of their own
    * and stepped like any change, with no entity moved. Their number.
    */
  private[runtime] def changed(keys: List[SourceKey]): IO[Long] =
    ref
      .modify { s =>
        val n = s.copy(
          version = s.version + 1,
          log = s.log.written(keys, s.version + 1)
        )
        (n, Frame(Nil, n, keys))
      }
      .flatMap(f => topic.publish1(f).as(f.state.version))
      .uncancelable

  /** Each fetch of `keys` has moved: logged as [[changed]] is, with its new
    * answer where `answers` has one. One without has none held any more, and
    * whoever still shows a reader asks for it again.
    */
  private[runtime] def rolled(
      keys: List[FetchKey],
      answers: Map[FetchRequest, HeldAnswer]
  ): IO[Unit] =
    logged(s =>
      keys -> keys.foldLeft(s.answers) {
        case (held, FetchKey.Closed(q)) =>
          answers.get(q).fold(held - q)(held.updated(q, _))
        case (held, _) => held
      }
    )

  /** A page's answers to fetches no answer was held of, each logged as moved.
    * One already held stays: only a roll replaces it, so an answer that was
    * slow to arrive never undoes a newer one.
    */
  private[runtime] def asked(answers: Map[FetchRequest, HeldAnswer]): IO[Unit] =
    logged { s =>
      val fresh = answers -- s.answers.keySet
      fresh.keys.map(FetchKey.Closed(_)).toList -> (s.answers ++ fresh)
    }

  // Nothing at all where there is no key.
  private def logged(
      f: StoreState => (List[FetchKey], Map[FetchRequest, HeldAnswer])
  ): IO[Unit] =
    ref
      .modify { s =>
        val (moved, answers) = f(s)
        if (moved.isEmpty) (s, None)
        else {
          val keys = moved.map(SourceKey.Fetch(_))
          val n = s.copy(
            version = s.version + 1,
            log = s.log.written(keys, s.version + 1),
            answers = answers
          )
          (n, Some(Frame(Nil, n, keys)))
        }
      }
      .flatMap(_.fold(IO.unit)(topic.publish1(_).void))
      .uncancelable

  /** `slug`'s renderer reads `reads` from now on, in place of what it read. A
    * renderer is `Ready` before its step gets here, so a change landing between
    * logged only what the old reads named: whatever the new ones add is logged
    * as moved, at a number of its own, since a session may already have been
    * sent the current one. `true` when something was, and a ring is owed. A
    * frame as any version is, though nobody else reads what it names: a page
    * waits for all its parts' steps to reach one version.
    */
  private[runtime] def watch(slug: String, reads: Watched): IO[Boolean] =
    ref
      .modify { s =>
        val watching = s.watching.updated(slug, reads)
        val union = Watched.union(watching.values)
        val owed = if (s.version == start) Nil else union.beyond(s.watched)
        val at = if (owed.isEmpty) s.version else s.version + 1
        val n = s.copy(
          version = at,
          watching = watching,
          watched = union,
          log = s.log.written(owed, at)
        )
        (n, Option.when(owed.nonEmpty)(Frame(Nil, n, owed)))
      }
      .flatMap(_.fold(IO.pure(false))(topic.publish1(_).as(true)))
      .uncancelable

  /** `slug` is gone or failed: nothing it read is owed any more. */
  private[runtime] def unwatch(slug: String): IO[Unit] =
    ref.update { s =>
      val watching = s.watching - slug
      s.copy(watching = watching, watched = Watched.union(watching.values))
    }

  // Test seam: an update reaches a subscriber as a change only once it holds
  // its seed; counting at the topic, an update could land in the seed instead.
  private[runtime] def changeSubscribers: Stream[IO, Int] = seeded.discrete
}

object StateStore {

  // Null is absent, so slot defaults apply (brightness while a light is off).
  def jsonToString(json: Json): String =
    if (json.isNull) "" else json.asString.getOrElse(json.noSpaces)

  private[runtime] def ingests(event: EntitiesEvent): List[Ingest] =
    event.added.toList.map { (id, full) =>
      Ingest.Replace(
        EntityState(
          id,
          full.state,
          full.attributes,
          EntityState.fromEpoch(full.lastUpdated.orElse(full.lastChanged))
        )
      )
    } ++
      event.changed.toList.map(Ingest.Merge(_, _)) ++
      event.removed.map(Ingest.Remove(_))

  /** The keys a change of `previous` to `current` logs: none for an entity
    * nothing reads, the entity for one that appeared, else each watched field
    * that differs. `candidates` are the attributes a delta names, so a `Merge`
    * is not diffed whole.
    */
  private[runtime] def moved(
      watched: Watched,
      previous: Option[EntityState],
      current: EntityState,
      candidates: Option[Iterable[String]]
  ): List[SourceKey] = {
    val id = current.entityId
    watched.byEntity.get(id) match
      case None     => Nil
      case Some(of) =>
        previous match
          case None      => List(SourceKey.Entity(id))
          case Some(was) =>
            def attrMoved(n: String): Boolean =
              was.attributes.get(n) != current.attributes.get(n)
            val fields: List[Field] = of match
              case Watched.Of.All =>
                val names = candidates.getOrElse(
                  was.attributes.keySet ++ current.attributes.keySet
                )
                (if (was.state != current.state) List(Field.State) else Nil) ++
                  names.iterator.distinct
                    .filter(attrMoved)
                    .map(Field.Attr(_))
              case Watched.Of.Fields(fs) =>
                fs.toList.filter {
                  case Field.State   => was.state != current.state
                  case Field.Attr(n) => attrMoved(n)
                }
            fields.map(SourceKey.Field(id, _))
  }

  /** The attributes a delta adds, changes or drops. */
  private[runtime] def named(delta: EntitiesEvent.Delta): List[String] =
    delta.plus.fold(List.empty[String])(_.attributes.keys.toList) ++
      delta.minus.fold(List.empty[String])(_.attributes)

  private[runtime] def merge(
      prev: EntityState,
      delta: EntitiesEvent.Delta
  ): EntityState = {
    val dropped = delta.minus.fold(List.empty[String])(_.attributes)
    val patched = delta.plus.fold(Map.empty[String, Json])(_.attributes)
    prev.copy(
      state = delta.plus.flatMap(_.state).getOrElse(prev.state),
      attributes = (prev.attributes -- dropped) ++ patched,
      lastUpdated = delta.plus
        .flatMap(p =>
          EntityState.fromEpoch(p.lastUpdated.orElse(p.lastChanged))
        )
        .orElse(prev.lastUpdated)
    )
  }

  /** A passive sink: [[HaFeed]] is its one driver, which keeps it to exactly
    * one state subscription to HA. Numbered from the clock, so a number a page
    * kept from before a restart is older than any of this process's.
    */
  def empty: IO[StateStore] =
    IO.realTime.flatMap(now => inMemory(Map.empty, now.toMillis))

  private[runtime] def inMemory(
      initial: Map[String, EntityState],
      start: Long = 0L
  ): IO[StateStore] =
    for {
      ref <- Ref[IO].of(StoreState(initial, start, SourceLog.empty))
      topic <- Topic[IO, Frame]
      seeded <- SignallingRef[IO].of(0)
    } yield new StateStore(ref, topic, seeded, start)

}
