package fh.view.build

import io.circe.Codec
import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*
import scala.util.Try

import NewCard.Arg

/** The call that makes a card, as `/edit`'s form shows it: `from` and `name`
  * are [[CardCatalogue]]'s. `options`: what is called on it, as `.icon(…)`, and
  * set in its braces, each as it is written.
  */
final case class CardCall(
    from: String,
    name: String,
    takes: List[CardCall.Given],
    options: List[String]
) derives Codec.AsObject

object CardCall {

  /** `arg` where the form could have written `text`. */
  final case class Given(text: String, arg: Option[Arg]) derives Codec.AsObject

  private[build] def of(
      card: Node,
      text: String,
      names: NewCard.Names
  ): Option[CardCall] =
    for {
      call <- callOf(card)
      (from, name) <- pathOf(call, text) match {
        case name :: Nil    => Some(names.file -> name)
        case module :: name =>
          names.moduleOf(module).map(_ -> name.mkString("."))
        case Nil => None
      }
    } yield CardCall(
      from,
      name,
      argumentsOf(call).map(a => Given(textOf(a, text), read(a, text, names))),
      optionsOf(card, text)
    )

  /** The arguments, in the order they are given. */
  private[build] def arguments(card: Node): List[Node] =
    callOf(card).toList.flatMap(argumentsOf)

  /** `c.row(…)` of `(c.row(…).columns(2)) { … }`. */
  private def callOf(node: Node): Option[Node] = {
    val parts = node.children.asScala.toList.filterNot(isComment)
    node.`type` match {
      case NodeType.OBJECT_ELEMENT | NodeType.NON_NULL_EXPR |
          NodeType.AMENDS_EXPR =>
        parts.headOption.flatMap(callOf)
      case NodeType.PARENTHESIZED_EXPR => parts.lift(1).flatMap(callOf)
      case NodeType.QUALIFIED_ACCESS_EXPR if parts.headOption.exists(calls) =>
        parts.headOption.flatMap(callOf)
      case NodeType.QUALIFIED_ACCESS_EXPR | NodeType.UNQUALIFIED_ACCESS_EXPR =>
        Option.when(calls(node))(node)
      case _ => None
    }
  }

  /** In the order they are written. */
  private def optionsOf(node: Node, text: String): List[String] = {
    val parts = node.children.asScala.toList.filterNot(isComment)
    node.`type` match {
      case NodeType.OBJECT_ELEMENT | NodeType.NON_NULL_EXPR =>
        parts.headOption.toList.flatMap(optionsOf(_, text))
      case NodeType.PARENTHESIZED_EXPR =>
        parts.lift(1).toList.flatMap(optionsOf(_, text))
      case NodeType.AMENDS_EXPR =>
        parts.headOption.toList.flatMap(optionsOf(_, text)) ++
          parts.drop(1).flatMap(membersOf).map(textOf(_, text))
      case NodeType.QUALIFIED_ACCESS_EXPR if parts.headOption.exists(calls) =>
        parts.headOption.toList.flatMap(optionsOf(_, text)) :+
          "." + textOf(parts.last, text)
      case _ => Nil
    }
  }

  private def membersOf(body: Node): List[Node] =
    Option(body.findChildByType(NodeType.OBJECT_MEMBER_ELEMENTS)).toList
      .flatMap(_.children.asScala)
      .filter(n => !isComment(n) && n.`type` != NodeType.SEMICOLON)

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
      case NodeType.SINGLE_LINE_STRING_LITERAL_EXPR =>
        string(node, text).map(Arg.Text(_))
      case NodeType.NEW_EXPR                              => Some(Arg.Cards)
      case NodeType.QUALIFIED_ACCESS_EXPR if !calls(node) =>
        path(node).collect {
          case (NewCard.Dump, List("entities", key)) => Arg.Entity(key)
          case (NewCard.Dump, List("areas", key))    => Arg.Area(key)
          case (NewCard.Dump, List("floors", key))   => Arg.Floor(key)
        }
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
