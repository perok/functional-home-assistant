package fh.view.build

import io.circe.Codec
import org.pkl.parser.syntax.generic.{Node, NodeType}
import org.pkl.parser.{GenericParser, GenericParserError, ParserError}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

import CardPlaces.Item

/** Where a card can go in the list it is written in, as edits of the text
  * around it (ADR 0037, *Who knows what*).
  */
object CardMoves {

  /** What to put in place of `from` to `to`, and which item the card is then.
    * Offsets are UTF-16's, as a browser counts too.
    */
  final case class Edit(from: Int, to: Int, insert: String, item: Item)
      derives Codec.AsObject

  /** `why` is said where a card can go neither way. */
  final case class Moves(
      up: Option[Edit],
      down: Option[Edit],
      why: Option[String]
  ) derives Codec.AsObject

  def of(text: String, item: Item): Moves =
    parsed(text) match {
      case None         => refused("The file has text that is not finished.")
      case Some(module) =>
        pathTo(module, item) match {
          case card :: list :: around =>
            madeOften(list :: around, text).fold(
              InList(text, item.file, list, card).moves
            )(refused)
          case _ => refused("It is no item of a list.")
        }
    }

  private def refused(why: String): Moves = Moves(None, None, Some(why))

  private def parsed(text: String): Option[Node] =
    try Some(new GenericParser().parseModule(text))
    catch { case _: GenericParserError | _: ParserError => None }

  /** From the item up to the module. */
  private def pathTo(module: Node, item: Item): List[Node] = {
    def in(node: Node, around: List[Node]): Option[List[Node]] =
      if (
        node.`type` == NodeType.OBJECT_ELEMENT &&
        node.span.lineBegin == item.line && node.span.colBegin == item.column
      ) Some(node :: around)
      else
        node.children.asScala.iterator
          .flatMap(in(_, node :: around))
          .nextOption()
    in(module, Nil).getOrElse(Nil)
  }

  /** What makes the card more than once, or could: an edit of it is one of all.
    */
  private def madeOften(around: List[Node], text: String): Option[String] =
    around.iterator
      .flatMap(node =>
        node.`type` match {
          case NodeType.FOR_GENERATOR =>
            Some(
              "It is written in a loop, so moving it would move it in every round."
            )
          case NodeType.FUNCTION_LITERAL_EXPR => Some(inFunction("a function"))
          case NodeType.CLASS_METHOD | NodeType.OBJECT_METHOD =>
            Some(
              inFunction(
                nameOf(node, text).fold("a function")("the function " + _)
              )
            )
          case _ => None
        }
      )
      .nextOption()

  private def inFunction(which: String): String =
    s"It is written in $which, so moving it would move it wherever that is used."

  private def nameOf(method: Node, text: String): Option[String] =
    Option(method.findChildByType(NodeType.METHOD_HEADER))
      .flatMap(h => Option(h.findChildByType(NodeType.IDENTIFIER)))
      .map(name => text.substring(start(name), end(name)))

  private def start(node: Node): Int = node.span.charIndex
  private def end(node: Node): Int = start(node) + node.span.length

  private def isItem(node: Node): Boolean = node.`type` match {
    case NodeType.OBJECT_ELEMENT | NodeType.OBJECT_SPREAD |
        NodeType.FOR_GENERATOR | NodeType.WHEN_GENERATOR =>
      true
    case _ => false
  }

  private def isComment(node: Node): Boolean = node.`type` match {
    case NodeType.LINE_COMMENT | NodeType.BLOCK_COMMENT |
        NodeType.DOC_COMMENT =>
      true
    case _ => false
  }

  /** What Pkl's parser takes into the expression before it: the comments after
    * a `!!`.
    */
  private def commentsEnding(node: Node): List[Node] = {
    val (comments, rest) =
      node.children.asScala.toList.reverse.span(isComment)
    if (comments.nonEmpty) comments.reverse
    else rest.headOption.fold(Nil)(commentsEnding)
  }

  private val LineEnd = """[ \t]*(//.*)?(?=\r?\n|\z)""".r
  private val NextLine = """[ \t]*\r?\n?[ \t]*""".r

  private final case class InList(
      text: String,
      file: String,
      list: Node,
      card: Node
  ) {
    private val parts =
      list.children.asScala.toList.flatMap(n => n :: commentsEnding(n))
    private val items = parts.filter(isItem)

    def moves: Moves = {
      val here = items.indexWhere(_ eq card)
      if (items.sizeIs == 1) refused("It is the only one in its list.")
      else
        Moves(
          up = items.lift(here - 1).map(swapped(_, card)),
          down = items.lift(here + 1).map(swapped(card, _)),
          why = None
        )
    }

    /** Each in the other's place, what stands between them left where it is. */
    private def swapped(first: Node, second: Node): Edit = {
      // Else a comment would take in what comes to stand after it.
      val trailing = List(first, second).forall(lineEnd(_).isDefined)
      def whole(item: Node): Span = Span(
        withComments(item),
        endOf(item) + lineEnd(item).filter(_ => trailing).fold(0)(_.length)
      )
      val (a, b) = (whole(first), whole(second))
      val between = text.substring(a.to, b.from)
      // Nothing need stand after a loop's `}`.
      val apart = if (between.exists("\n;".contains(_))) between else "; "
      val (one, two) =
        (text.substring(a.from, a.to), text.substring(b.from, b.to))
      val insert = two + apart + one
      val at =
        if (card eq first) start(card) + two.length + apart.length
        else a.from + (start(card) - b.from)
      Edit(a.from, b.to, insert, itemAt(text.take(a.from) + insert, at))
    }

    /** Without the comments its node may end in. */
    private def endOf(item: Node): Int =
      commentsEnding(item).headOption
        .fold(end(item))(c => text.take(start(c)).stripTrailing.length)

    /** What stands after `item`, where that is nothing but a comment. */
    private def lineEnd(item: Node): Option[String] =
      LineEnd
        .findPrefixOf(text.subSequence(endOf(item), text.length))
        .map(_.stripTrailing)

    /** Where `item` starts with the comments right above it, which are about
      * it.
      */
    private def withComments(item: Node): Int = {
      @tailrec def above(from: Int, before: List[Node]): Int = before match {
        case c :: rest
            if isComment(c) && startsLine(c) &&
              NextLine.matches(text.substring(end(c), from)) =>
          above(start(c), rest)
        case _ => from
      }
      above(
        start(item),
        parts
          .takeWhile(_ ne item)
          .filterNot(_.`type` == NodeType.SEMICOLON)
          .reverse
      )
    }

    private def startsLine(node: Node): Boolean =
      text
        .substring(text.lastIndexOf('\n', start(node) - 1) + 1, start(node))
        .isBlank

    private def itemAt(text: String, at: Int): Item =
      Item(
        file,
        text.iterator.take(at).count(_ == '\n') + 1,
        at - text.lastIndexOf('\n', at - 1)
      )
  }

  private final case class Span(from: Int, to: Int)
}
