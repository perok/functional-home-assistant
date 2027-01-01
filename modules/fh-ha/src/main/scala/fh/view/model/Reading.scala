package fh.view.model

import cats.syntax.all.*
import fh.view.FHError
import fh.view.fetch.{EditorFetch, FetchKey, FetchRequest, Provider, TextPlace}
import fh.view.history.Window
import fh.view.runtime.decide.Evaluator
import io.circe.{Decoder, DecodingFailure}
import io.circe.derivation.Configuration

// The wire names each case exactly as here (`WireShapeSuite` checks Pkl's
// literals).
given Configuration =
  Configuration.default.withDefaults
    .withDiscriminator("kind")
    .withTransformMemberNames(Strict.wireName)

/** A value written down, or picked from a table the build checked whole by what
  * `by` reads: a node variable's value, or anything else a value can read
  * (issue #209). The case whose `is` equals it, else `otherwise`, else no
  * value. `A` never depends on the key at render, so only `by` is an
  * expression. Deciding is the compile's (`Ready.Compile`), since `by` needs
  * the evaluator: this is data, and [[decide]] takes `by`'s answer.
  */
enum Choice[+A] derives CanEqual:
  case Fixed(value: A)
  case Chosen(by: ValueExpr, cases: List[Case[A]], otherwise: Option[A] = None)

  /** The node variables `by` reads: a write to one is refused where no case
    * takes its value and there is no `otherwise`.
    */
  def variables: List[String] = this match
    case Fixed(_)         => Nil
    case Chosen(by, _, _) => by.variables

  /** The entities `by` reads, which wake its reader as any entity read does. */
  def entities: List[String] = this match
    case Fixed(_)         => Nil
    case Chosen(by, _, _) => by.entities

  /** [[entities]] with the part each read takes. */
  def fields: List[EntityRead] = this match
    case Fixed(_)         => Nil
    case Chosen(by, _, _) => by.fields

  /** Whether the viewer's variables alone decide `by` (it reads no entity and
    * no fetch) with no `otherwise` to fall back on: then a value no case
    * [[takes]] is refused at the write and checked at the declared value.
    */
  def refusesUntaken: Boolean = this match
    case Chosen(by, _, None) => by.entities.isEmpty && by.fetches.isEmpty
    case _                   => false

  /** Whether a case takes what `by` read. */
  def takes(read: Any): Boolean = Choice.keyOf(read).exists(table.contains)

  def all: List[A] = this match
    case Fixed(a)                    => List(a)
    case Chosen(_, cases, otherwise) => cases.map(_.value) ++ otherwise

  def map[B](f: A => B): Choice[B] = this match
    case Fixed(a)                     => Fixed(f(a))
    case Chosen(by, cases, otherwise) =>
      Chosen(by, cases.map(c => Case(c.is, f(c.value))), otherwise.map(f))

  /** The values with their case's position, which a fixed one has at 0. */
  def indexed: List[(Int, A)] = this match
    case Fixed(a)         => List(0 -> a)
    case Chosen(_, cs, _) => cs.zipWithIndex.map((c, i) => i -> c.value)

  /** Each case's value by its key's [[Lit.key]], the first of a repeated key
    * winning; `validate` refuses one.
    */
  lazy val table: Map[String, A] = this match
    case Fixed(_)         => Map.empty
    case Chosen(_, cs, _) => cs.reverse.map(c => Lit.key(c.is) -> c.value).toMap

  /** `answer` is what `by` reads now. */
  def decide(answer: ValueExpr => Any): Option[A] = this match
    case Fixed(a)                     => Some(a)
    case c @ Chosen(by, _, otherwise) =>
      Choice.keyOf(answer(by)).flatMap(c.table.get).orElse(otherwise)

  def key(of: A => String): String = this match
    case Fixed(a)                     => of(a)
    case Chosen(by, cases, otherwise) =>
      s"$$${by.inputKey.length}:${by.inputKey}{" + cases
        .map(c => s"${Lit.key(c.is)}=${of(c.value)}")
        .mkString(";") + "}" + otherwise.fold("")(a => s"|else=${of(a)}")

/** One case of a [[Choice.Chosen]]: its value where `by` reads `is`. */
final case class Case[+A](is: Lit, value: A) derives CanEqual

object Choice:

  /** What `by` may read as: what a case's literal can spell. */
  val KeyTypes: Set[ValueType] =
    Set(ValueType.Text, ValueType.Bool, ValueType.Int)

  /** The node variable `by` is exactly, which a pick decides by a lookup of its
    * value in the viewer's session.
    */
  def plainVariable(by: ValueExpr): Option[String] = by match
    case ValueExpr(Value.Var(name), Nil, _, _) => Some(name)
    case _                                     => None

  /** A value's key as a case's `is` is keyed, or none for a value no literal
    * spells: a `by` reads text, a bool or a whole number.
    */
  def keyOf(v: Any): Option[String] = v match
    case s: String            => Some(Lit.key(Lit.Text(s)))
    case b: java.lang.Boolean => Some(Lit.key(Lit.Bool(b.booleanValue)))
    case n: java.lang.Long    => Some(Lit.key(Lit.Whole(n.longValue)))
    case n: java.lang.Integer => Some(Lit.key(Lit.Whole(n.longValue)))
    case _                    => None

  /** `{"kind": "Chosen", "by": <value>, "cases": [{"is": …, "value": …}],
    * "otherwise": …}`, else the value. A list, since a JSON object's keys are
    * strings and typing them by `by` would derive in the decoder.
    */
  given [A: Decoder]: Decoder[Choice[A]] = Decoder.instance { c =>
    c.get[String]("kind") match
      case Right("Chosen") =>
        Strict.only(c, Set("kind", "by", "cases", "otherwise")) *> (
          c.get[ValueExpr]("by"),
          c.get[List[Case[A]]]("cases"),
          c.getOrElse[Option[A]]("otherwise")(None)
        ).mapN(Chosen(_, _, _))
      case _ => c.as[A].map(Fixed(_))
  }

object Case:
  given [A: Decoder]: Decoder[Case[A]] = Decoder.instance { c =>
    Strict.only(c, Set("is", "value")) *>
      (c.get[Lit]("is"), c.get[A]("value")).mapN(Case(_, _))
  }

/** A fetch as authored, a case for each of [[FetchRequest]]'s. */
enum FetchTemplate derives CanEqual:

  /** `entity`'s past over a window, written down or chosen. */
  case History(entity: String, window: Choice[Window])

  /** [[EditorFetch.Card]] of the card that stands where the node variable `at`
    * says ([[TextPlace.posted]]).
    */
  case Card(at: String)

  /** One of [[EditorFetch]] that is whole as written. */
  case Editor(fetch: EditorFetch)

  /** What decides the request, where it is not written down. */
  lazy val by: Option[ValueExpr] = this match
    case History(_, Choice.Chosen(by, _, _)) => Some(by)
    case History(_, Choice.Fixed(_))         => None
    case Card(at)                            => Some(ValueExpr(Value.Var(at)))
    case _: Editor                           => None

  def provider: Provider = this match
    case _: History => Provider.History
    case _: Card    => Provider.Editor
    case _: Editor  => Provider.Editor

  /** What its answer is, to whoever reads it. */
  def output: ValueType = this match
    case _: History          => ValueType.Series
    case _: Card | _: Editor => ValueType.Json

  def variables: List[String] = by.toList.flatMap(_.variables)

  /** [[ValueExpr.perViewer]] of what reads its answer. */
  def perViewer: Boolean = provider.ofSession || by.exists(_.perViewer)

  /** The entities [[by]] reads, which wake its reader as any entity read does.
    */
  def entities: List[String] = by.toList.flatMap(_.entities)

  /** [[entities]] with the part each read takes. */
  def fields: List[EntityRead] = by.toList.flatMap(_.fields)

  /** The one request it can ask, where it is written down. */
  def closed: Option[FetchRequest] = this match
    case History(entity, Choice.Fixed(w)) =>
      Some(FetchRequest.History(entity, w))
    case Editor(fetch) => Some(FetchRequest.Editor(fetch))
    case _             => None

  /** No value where [[by]] decides none: it asks nothing. */
  def resolve(answer: ValueExpr => Any): Option[FetchRequest] = this match
    case History(entity, window) =>
      window.decide(answer).map(FetchRequest.History(entity, _))
    case Card(_) =>
      by.map(answer)
        .collect { case at: String => at }
        .flatMap(TextPlace.posted(_).toOption)
        .map(at => FetchRequest.Editor(EditorFetch.Card(at)))
    case _: Editor => closed

  lazy val key: String = this match
    case History(entity, window) => s"history($entity,${window.key(_.key)})"
    case Card(at)                => s"editor.card($at)"
    case Editor(fetch)           => s"editor.$fetch"

object FetchTemplate:

  /** A `by` read at the declared values `scope`, over no state, as the build
    * reads one: a read of an entity is null there, so it decides no case.
    */
  def atDeclared(scope: Map[String, Option[String]]): ValueExpr => Any = by =>
    Evaluator
      .compile(by, Evaluator.Scope())
      .fold(
        _ => null,
        _.run(
          null,
          Map.empty,
          Evaluator.Lookup.of(scope.collect { case (n, Some(v)) => n -> v })
        )
      )

  given Decoder[FetchTemplate] = Decoder.instance { c =>
    def unknown(what: String, name: String, known: String) =
      Left(
        DecodingFailure(s"unknown $what '$name' — one of $known", c.history)
      )
    c.get[String]("provider").flatMap {
      case Provider.History.name =>
        (c.get[String]("entity"), c.get[Choice[Window]]("window"))
          .mapN(History(_, _))
      case Provider.Editor.name =>
        c.get[String]("name").flatMap {
          case "card"  => c.get[String]("at").map(Card(_))
          case "build" => Right(Editor(EditorFetch.Build))
          case "files" => Right(Editor(EditorFetch.Files))
          case other   =>
            unknown("fetch of the editor", other, "card, build, files")
        }
      case other =>
        unknown(
          "provider",
          other,
          Provider.values.map(_.name).mkString(", ")
        )
    }
  }

/** What a slot asks, unresolved; [[SlotRead]] is it resolved for one render.
  * Its answer is read as `stage` makes it.
  */
case class SlotAsk(fetch: FetchTemplate, stage: Step.FetchStage)
    derives CanEqual:

  /** `answer` is what its window's `by` reads now; none where the choice
    * decides no case, which asks nothing. `key` is the declaration's.
    */
  def resolve(answer: ValueExpr => Any, key: FetchKey): Option[SlotRead] =
    fetch.resolve(answer).map(SlotRead(_, stage, key))

  /** A window written down: what a decision reads, the same for every viewer,
    * where `validate` refuses a chosen one.
    */
  def fixed: SlotRead = fetch.closed.fold(
    throw FHError.internal(s"${fetch.key} reached a decision chosen")
  )(SlotRead(_, stage))

object SlotAsk:
  /** What a decision reads of `fetches`, raw. */
  def decision(fetches: List[FetchTemplate]): Set[SlotRead] =
    fetches.map(SlotAsk(_, Step.Json).fixed).toSet

/** Fetch and stage: two sizes of one chart share a fetch, not bytes. `key` is
  * the declaration it was closed from, which its provider ticks (ADR 0031).
  */
case class SlotRead(
    fetch: FetchRequest,
    stage: Step.FetchStage,
    key: FetchKey
) derives CanEqual

object SlotRead:
  /** A window written down: its request is its key. */
  def apply(fetch: FetchRequest, stage: Step.FetchStage): SlotRead =
    SlotRead(fetch, stage, FetchKey.Closed(fetch))

/** When a slot is read, and whether that is a reason to re-render:
  *
  *   - `live`: every render, and a change is a render (joins the reverse index
  *     and the render key).
  *   - `onRender`: every render, never a reason for one — a name, a unit. The
  *     only mode structure may use on an entity.
  *   - `once`: memoized per (entity, transform) for the renderer's life, for a
  *     pure function of which entity it is. A rename would not show until
  *     rebuild.
  *
  * Three values, not two flags: `(wake me, never re-read)` is incoherent.
  */
enum Reads(val wire: String) derives CanEqual:
  case Live extends Reads("live")
  case OnRender extends Reads("onRender")
  case Once extends Reads("once")

object Reads:
  given Decoder[Reads] = Decoder[String].emap(s =>
    values
      .find(_.wire == s)
      .toRight(
        s"unknown reads '$s' — one of ${values.map(_.wire).mkString(", ")}"
      )
  )

/** What a card reads a slot's value as, which names the hole it is placed in:
  * `{{x}}`, `{{{x}}}`, or a section. A `Bool` slot decides a class or an
  * attribute by truthiness, where the string `"false"` is ON, so the build
  * refuses a reading on one that does not produce a bool.
  */
enum SlotType(val wire: String) derives CanEqual:
  case Text extends SlotType("text")
  case TextRaw extends SlotType("textRaw")
  case Bool extends SlotType("bool")

  /** A number at both ends: unquoted in a signal and a seed, so a binding reads
    * it as one (a range input's `data-bind` keeps a string a string).
    */
  case Number extends SlotType("number")

object SlotType:
  given Decoder[SlotType] = Decoder[String].emap(s =>
    values.find(_.wire == s).toRight(s"unknown slot type: $s")
  )

enum Op:
  case Eq, Ne, Lt, Lte, Gt, Gte

object Op:
  given Decoder[Op] = Decoder[String].emap(s =>
    values
      .find(_.toString.equalsIgnoreCase(s))
      .toRight(s"unknown op: $s")
  )
