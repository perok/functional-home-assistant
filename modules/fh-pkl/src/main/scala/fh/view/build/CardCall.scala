package fh.view.build

import io.circe.Codec
import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*
import scala.util.Try

import NewCard.Arg

/** The call that makes a card, as the editor's form shows it: `from` and `name`
  * are [[CardCatalogue]]'s. `options`: what is called on it, as `.icon(…)`, and
  * set in its braces, in the order they are written.
  */
final case class CardCall(
    from: String,
    name: String,
    takes: List[CardCall.Given],
    options: List[CardCall.Extra]
) derives Codec.AsObject

object CardCall {

  /** `arg` where the form could have written `text`. */
  final case class Given(text: String, arg: Option[Arg]) derives Codec.AsObject

  /** `name`: `icon` of `.icon(…)`, and of `icon = …` in the braces, which says
    * the same; none of anything else there, such as a loop. `remove`: the text
    * without it.
    */
  final case class Extra(
      text: String,
      name: Option[String],
      takes: List[Given],
      remove: CardEdits.Edit
  ) derives Codec.AsObject

  /** An [[Extra]] in the text. */
  private[build] enum Written {
    case Called(access: Node)
    case InBraces(amended: Node, member: Node)
  }

  private[build] def of(
      card: Node,
      text: String,
      names: NewCard.Names,
      without: Written => CardEdits.Edit
  ): Option[CardCall] =
    for {
      call <- callOf(card)
      (from, name) <- pathOf(call, text) match {
        case name :: Nil    => Some(names.file -> name)
        case module :: name =>
          names.moduleOf(module).map(_ -> name.mkString("."))
        case Nil => None
      }
    } yield {
      def shown(node: Node) = Given(textOf(node, text), read(node, text, names))
      CardCall(
        from,
        name,
        argumentsOf(call).map(shown),
        extrasOf(card).map(extra =>
          Extra(
            extra match {
              case Written.Called(access) =>
                "." + textOf(partsOf(access).last, text)
              case Written.InBraces(_, member) => textOf(member, text)
            },
            nameOf(extra, text),
            valuesOf(extra).map(shown),
            without(extra)
          )
        )
      )
    }

  /** The arguments, in the order they are given: of the call that makes the
    * card, or of its `extra`.
    */
  private[build] def arguments(card: Node, extra: Option[Int]): List[Node] =
    extra match {
      case None    => callOf(card).toList.flatMap(argumentsOf)
      case Some(i) => extrasOf(card).lift(i).toList.flatMap(valuesOf)
    }

  private def partsOf(node: Node): List[Node] =
    node.children.asScala.toList.filterNot(isComment)

  /** `c.row(…).columns(2)` of `(c.row(…).columns(2)) { … }`: what another call
    * can be put after.
    */
  private[build] def chainOf(node: Node): Option[Node] =
    node.`type` match {
      case NodeType.OBJECT_ELEMENT | NodeType.NON_NULL_EXPR |
          NodeType.AMENDS_EXPR =>
        partsOf(node).headOption.flatMap(chainOf)
      case NodeType.PARENTHESIZED_EXPR =>
        partsOf(node).lift(1).flatMap(chainOf)
      case NodeType.QUALIFIED_ACCESS_EXPR | NodeType.UNQUALIFIED_ACCESS_EXPR =>
        Option.when(calls(node))(node)
      case _ => None
    }

  /** What `.icon(…)` is called on. */
  private[build] def calledOn(access: Node): Option[Node] =
    Option
      .when(access.`type` == NodeType.QUALIFIED_ACCESS_EXPR)(
        partsOf(access).head
      )
      .filter(calls)

  /** `c.row(…)` of `(c.row(…).columns(2)) { … }`. */
  private def callOf(node: Node): Option[Node] =
    chainOf(node).flatMap(chain => calledOn(chain).fold(Some(chain))(callOf))

  private def extrasOf(node: Node): List[Written] =
    node.`type` match {
      case NodeType.OBJECT_ELEMENT | NodeType.NON_NULL_EXPR =>
        partsOf(node).headOption.toList.flatMap(extrasOf)
      case NodeType.PARENTHESIZED_EXPR =>
        partsOf(node).lift(1).toList.flatMap(extrasOf)
      case NodeType.AMENDS_EXPR =>
        extrasOf(partsOf(node).head) ++
          membersOf(node).filterNot(isComment).map(Written.InBraces(node, _))
      case NodeType.QUALIFIED_ACCESS_EXPR =>
        calledOn(node).toList.flatMap(extrasOf(_) :+ Written.Called(node))
      case _ => Nil
    }

  /** What stands in the braces of `amended`, comments too. */
  private[build] def membersOf(amended: Node): List[Node] =
    listOf(amended).toList
      .flatMap(_.children.asScala)
      .filter(_.`type` != NodeType.SEMICOLON)

  private[build] def listOf(amended: Node): Option[Node] =
    Option(amended.findChildByType(NodeType.OBJECT_BODY))
      .flatMap(b => Option(b.findChildByType(NodeType.OBJECT_MEMBER_ELEMENTS)))

  private def nameOf(extra: Written, text: String): Option[String] =
    (extra match {
      case Written.Called(access)      => partsOf(access).lastOption
      case Written.InBraces(_, member) => plainName(member)
    }).flatMap(n => Option(n.findChildByType(NodeType.IDENTIFIER)))
      .map(textOf(_, text).stripPrefix("`").stripSuffix("`"))

  /** Of `icon = …`, and not of `local icon = …` or `icon: String = …`. */
  private def plainName(member: Node): Option[Node] =
    for {
      header <- Option(member.findChildByType(NodeType.OBJECT_PROPERTY_HEADER))
      if member.findChildByType(NodeType.TYPE_ANNOTATION) == null
      name <- Option(
        header.findChildByType(NodeType.OBJECT_PROPERTY_HEADER_BEGIN)
      )
      if name.findChildByType(NodeType.MODIFIER_LIST) == null
    } yield name

  /** What an option is given: `icon { … }` its braces. */
  private def valuesOf(extra: Written): List[Node] = extra match {
    case Written.Called(access)      => argumentsOf(access)
    case Written.InBraces(_, member) =>
      for {
        _ <- plainName(member).toList
        n <- member.children.asScala.toList
        value <- n.`type` match {
          case NodeType.OBJECT_PROPERTY_BODY => partsOf(n)
          case NodeType.OBJECT_BODY          => List(n)
          case _                             => Nil
        }
      } yield value
  }

  private[build] def calls(node: Node): Boolean =
    node.`type` == NodeType.ARGUMENT_LIST || node.children.asScala.exists(calls)

  private def isComment(node: Node): Boolean = node.`type` match {
    case NodeType.LINE_COMMENT | NodeType.BLOCK_COMMENT => true
    case _                                              => false
  }

  /** `List("c", "tap", "toggle")` of `c.tap.toggle(…)`; empty where something
    * else than a name is in it.
    */
  private def pathOf(node: Node, text: String): List[String] =
    node.`type` match {
      case NodeType.UNQUALIFIED_ACCESS_EXPR =>
        Option(node.findChildByType(NodeType.IDENTIFIER)).toList
          .map(textOf(_, text).stripPrefix("`").stripSuffix("`"))
      case NodeType.QUALIFIED_ACCESS_EXPR =>
        val parts = node.children.asScala.toList
          .filter(n => !isComment(n) && n.`type` != NodeType.OPERATOR)
          .map(pathOf(_, text))
        if (parts.exists(_.isEmpty)) Nil else parts.flatten
      case _ => Nil
    }

  /** Of the call itself: of what is called last in it. */
  private def argumentsOf(call: Node): List[Node] =
    Option(call.findChildByType(NodeType.ARGUMENT_LIST)) match {
      case Some(list) =>
        Option(list.findChildByType(NodeType.ARGUMENT_LIST_ELEMENTS)).toList
          .flatMap(_.children.asScala)
          .filter(n => !isComment(n) && n.`type` != NodeType.COMMA)
      case None =>
        call.children.asScala.lastOption.toList.flatMap(argumentsOf)
    }

  private def read(
      node: Node,
      text: String,
      names: NewCard.Names
  ): Option[Arg] = {
    def path(of: Node): Option[(String, List[String])] =
      pathOf(of, text) match {
        case module :: rest => names.moduleOf(module).map(_ -> rest)
        case Nil            => None
      }
    node.`type` match {
      case NodeType.INT_LITERAL_EXPR | NodeType.FLOAT_LITERAL_EXPR |
          NodeType.UNARY_MINUS_EXPR =>
        Try(BigDecimal(textOf(node, text))).toOption.map(Arg.Number(_))
      case NodeType.BOOL_LITERAL_EXPR =>
        textOf(node, text).toBooleanOption.map(Arg.Switch(_))
      case NodeType.SINGLE_LINE_STRING_LITERAL_EXPR =>
        string(node, text).map(Arg.Text(_))
      case NodeType.NEW_EXPR                              => Some(Arg.Cards)
      case NodeType.QUALIFIED_ACCESS_EXPR if !calls(node) =>
        path(node).collect { case (NewCard.Dump, List(in, key)) =>
          in match {
            case "areas"  => Some(Arg.Area(key))
            case "floors" => Some(Arg.Floor(key))
            case _        => PklDump.entityOf(in, key).map(Arg.Entity(_))
          }
        }.flatten
      case NodeType.QUALIFIED_ACCESS_EXPR
          if !node.children.asScala.headOption.exists(calls) =>
        val given_ = argumentsOf(node).map(read(_, text, names))
        path(node).zip(Some(given_)).collect {
          case (
                (NewCard.Library, List("tap", "toggle")),
                List(Some(Arg.Entity(key)))
              ) =>
            Arg.Toggle(key)
          case (
                (NewCard.Library, List("view", "navigate")),
                List(Some(Arg.Text(to)))
              ) =>
            Arg.Open(to)
        }
      case _ => None
    }
  }

  /** What a `"…"` with nothing put into it says. */
  private def string(node: Node, text: String): Option[String] = {
    val parts = node.children.asScala.toList
    if (!parts.headOption.exists(textOf(_, text) == "\"")) None
    else
      parts
        .drop(1)
        .dropRight(1)
        .foldLeft(Option("")) { (said, part) =>
          val raw = textOf(part, text)
          said.flatMap(s =>
            part.`type` match {
              case NodeType.STRING_CHARS  => Some(s + raw)
              case NodeType.STRING_ESCAPE => escaped(raw).map(s + _)
              case _                      => None
            }
          )
        }
  }

  private def escaped(raw: String): Option[String] = raw match {
    case "\\n"  => Some("\n")
    case "\\t"  => Some("\t")
    case "\\r"  => Some("\r")
    case "\\\"" => Some("\"")
    case "\\\\" => Some("\\")
    case _      =>
      Try(
        Character.toString(
          Integer.parseInt(raw.stripPrefix("\\u{").stripSuffix("}"), 16)
        )
      ).toOption
  }

  private def textOf(node: Node, text: String): String =
    text.substring(
      node.span.charIndex,
      node.span.charIndex + node.span.length
    )
}
