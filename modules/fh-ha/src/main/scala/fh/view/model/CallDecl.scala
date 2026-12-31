package fh.view.model

import fh.view.fetch.ProviderCommand
import io.circe.{Decoder, DecodingFailure}
import io.circe.derivation.ConfiguredDecoder

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.collection.immutable.ListMap

/** A call a tap declares (Pkl's `slotMod.CallDecl`), one kind per call, picked
  * by `kind` on the wire. The server runs its own evaluation at the press; the
  * page only names the call by [[id]] (ADR 0023).
  */
enum CallDecl derives CanEqual:

  /** What HA is asked, every part a value expression. A target key holds
    * expressions each giving an id or a list of them, the key's ids their
    * concatenation. No key is a service that takes no target.
    */
  case Service(
      service: ValueExpr,
      target: ListMap[IdKind, List[ValueExpr]],
      data: ListMap[String, ValueExpr] = ListMap.empty,
      exclude: ListMap[IdKind, List[ValueExpr]] = ListMap.empty
  )

  /** This viewer's choice of the node variable `variable`, its declarer the
    * nearest one at the pressing node; `None` clears the choice.
    */
  case SetVar(variable: String, value: Option[Choosing])

  /** What a provider does, given what the press posts as `input`: typed by the
    * command, which reads it (ADR 0031).
    */
  case Command(command: ProviderCommand, input: PostedJson)

  /** Each of `steps` in turn, a refused one ending the press (ADR 0019). */
  case Sequence(steps: List[CallDecl])

  /** What it does, in order: itself, or every step's. */
  def each: List[CallDecl.Step] = this match
    case s: Service      => List(s)
    case v: SetVar       => List(v)
    case c: Command      => List(c)
    case Sequence(steps) => steps.flatMap(_.each)

  def all: List[ValueExpr] = each.flatMap {
    case Service(service, target, data, exclude) =>
      service :: target.values.flatten.toList ++
        exclude.values.flatten ++ data.values
    case SetVar(_, value) =>
      value.toList.collect { case Choosing.Posted(key) =>
        ValueExpr(Value.Posted(key, ValueType.Text))
      }
    case Command(_, input) =>
      List(ValueExpr(Value.Posted(input.key, ValueType.Json)))
  }

  /** What it does, besides what it reaches: the fields a node can see. */
  def doing: List[(CallField, ValueExpr)] =
    each.zipWithIndex.flatMap {
      case (s: Service, i) =>
        ((CallField.Service -> s.service) ::
          s.data.toList.map((k, e) => CallField.Data(k) -> e))
          .map((f, e) => (if (i == 0) f else CallField.Later(i + 1, f)) -> e)
      case (_: SetVar | _: Command, _) => Nil
    }

  lazy val id: CallId = CallId.of(this)

  /** How a message names it. */
  def named: String = this match
    case s: Service   => s"the call ${s.service.literal.getOrElse(id)}"
    case SetVar(v, _) => s"the choice of '$v'"
    case c: Command   => s"the command ${c.command.key}"
    case s: Sequence  => s.each.map(_.named).mkString(", then ")

/** The key a press posts a value of any shape under. A service takes none: what
  * Home Assistant is sent has a type of its own per field.
  */
final case class PostedJson(key: String) derives CanEqual, Decoder

/** What a choice sets its variable to. */
enum Choosing derives CanEqual:
  case Written(value: VarValue)

  /** The text the press posts under `key`, which every reader of the variable
    * has to take (ADR 0033).
    */
  case Posted(key: String)

object Choosing:
  import io.github.iltotore.iron.circe.given

  /** A token, or a posted text as a call's data has one. */
  given Decoder[Choosing] = Decoder.instance { c =>
    if (c.value.isString) c.as[VarValue].map(Written(_))
    else
      c.as[Value].flatMap {
        case Value.Posted(key, ValueType.Text) => Right(Posted(key))
        case _                                 =>
          Left(
            DecodingFailure(
              "a variable is set to a token, or to a posted text",
              c.history
            )
          )
      }
  }

/** A field of what a call does, as `seen` posts it: `{service, data: {k}}`, and
  * a later step's by its name, `'2.service'`.
  */
enum CallField derives CanEqual:
  case Service
  case Data(key: String)
  case Later(step: Int, field: CallField)

  def name: String = this match
    case Service            => "service"
    case Data(key)          => s"data.$key"
    case Later(step, field) => s"$step.${field.name}"

object CallDecl:
  type Step = Service | SetVar | Command

  import Strict.listMap

  given Decoder[CallDecl] =
    ConfiguredDecoder.derived(using Strict.configuration)

/** A declared call's id: equal declarations share one, and a declaration's key
  * order does not move it.
  */
opaque type CallId <: String = String

object CallId:

  /** Over [[ValueExpr.inputKey]], which is injective and names every entity,
    * each key's entries sorted.
    */
  def of(d: CallDecl): CallId =
    MessageDigest
      .getInstance("SHA-256")
      .digest(canonical(d).getBytes(StandardCharsets.UTF_8))
      .take(8)
      .map(b => f"$b%02x")
      .mkString

  private def canonical(d: CallDecl): String =
    def sized(s: String) = s"${s.length}:$s"
    def keyed(m: Iterable[(String, String)]) =
      m.toList.sortBy(_._1).map((k, v) => sized(k) + sized(v)).mkString
    def ids(m: Iterable[(IdKind, List[ValueExpr])]) =
      sized(
        keyed(
          m.map((k, es) => k.key -> es.map(e => sized(e.inputKey)).mkString)
        )
      )
    // A service call's canonical form names no kind, so no id moved with the
    // union; it opens with a digit, which another kind's never does.
    d match
      case CallDecl.Service(service, target, data, exclude) =>
        sized(service.inputKey) + ids(target) + ids(exclude) +
          sized(keyed(data.map((k, e) => k -> e.inputKey)))
      case CallDecl.SetVar(variable, value) =>
        "SetVar" + sized(variable) + value.fold("-") {
          case Choosing.Written(v) => sized(v)
          case Choosing.Posted(k)  => "posted" + sized(k)
        }
      case CallDecl.Command(command, input) =>
        "Command" + sized(command.key) + sized(input.key)
      case s: CallDecl.Sequence =>
        "Sequence" + s.each.map(step => sized(canonical(step))).mkString

  /** As the route names it; whether it is declared is the dashboard's. */
  def parse(s: String): CallId = s
