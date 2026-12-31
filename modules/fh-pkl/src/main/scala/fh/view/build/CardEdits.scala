package fh.view.build

import io.circe.{Codec, Decoder}
import org.pkl.parser.syntax.generic.{Node, NodeType}
import org.pkl.parser.{GenericParser, GenericParserError, ParserError}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

import CardPlaces.Item

/** What can be done to a card where it is written, as edits of the text around
  * it (ADR 0037).
  */
object CardEdits {

  /** What to put in place of `from` to `to`. Offsets are UTF-16's, as a browser
    * counts too.
    */
  final case class Change(from: Int, to: Int, insert: String)
      derives Codec.AsObject

  /** `changes` are all of the text there was, in its order, and apart. `item`:
    * which the card is then, if it still is.
    */
  final case class Edit(changes: List[Change], item: Option[Item])
      derives Codec.AsObject

  /** Where a card is put: after another in its list, or last inside one that
    * holds cards.
    */
  enum Where derives CanEqual { case After, Inside }

  object Where {
    given Decoder[Where] = Decoder.decodeString.emap {
      case "after"  => Right(After)
      case "inside" => Right(Inside)
      case other    => Left(s"'$other' is no place")
    }
  }

  /** `why`: what is to be said where a card can go neither way. `after` and
    * `inside`: whether another can be put there. `call`: what makes it, where
    * that is a function with a name.
    */
  final case class Can(
      up: Option[Edit],
      down: Option[Edit],
      remove: Option[Edit],
      after: Boolean,
      inside: Boolean,
      why: Option[String],
      call: Option[CardCall] = None
  ) derives Codec.AsObject

  def of(text: String, item: Item): Can =
    (for {
      module <- parsed(text)
      card <- placed(module, text, item)
      // Nothing is written, so it is no matter which the workspace has.
      names = NewCard.Names(item.file, text, module, ownComponents = false)
    } yield card.can
      .copy(call = CardCall.of(card.card, text, names, card.without)))
      .fold(none, identity)

  /** Nothing can be, for `why`. */
  def none(why: String): Can = Can(None, None, None, false, false, Some(why))

  /** The card at `item`, with what is about it, put by the one at `to`. */
  def move(
      text: String,
      item: Item,
      to: Item,
      where: Where
  ): Either[String, Edit] =
    for {
      module <- parsed(text)
      card <- placed(module, text, item)
      by <- placed(module, text, to)
      _ <- Either.cond(
        !within(by.card, card.card),
        (),
        "A card cannot be put by itself, or inside itself."
      )
      put <- by.put(card.taken, where)
      cut = card.cut
      changes =
        if (put.at.from <= cut.from) List(put.at, cut) else List(cut, put.at)
      after = made(text, changes)
      _ <- Either.cond(
        (put.at.from <= cut.from || put.at.from >= cut.to) && after != text,
        (),
        "It is there already."
      )
    } yield {
      val gone = if (put.at.from >= cut.to) cut.to - cut.from else 0
      val at = put.at.from + put.start - gone
      Edit(changes, Some(itemAt(item.file, after, at)))
    }

  /** `card` written by the one at `to`, with the imports it needs. */
  def add(
      text: String,
      to: Item,
      where: Where,
      card: NewCard,
      ownComponents: Boolean
  ): Either[String, Edit] =
    for {
      module <- parsed(text)
      by <- placed(module, text, to)
      names = NewCard.Names(to.file, text, module, ownComponents)
      written = NewCard.write(card, names)
      put <- by.put(Taken(written.text, 0), where)
    } yield {
      val changes = written.imports.toList :+ put.at
      val at = put.at.from + put.start +
        written.imports.fold(0)(_.insert.length)
      // Several cards are no one item.
      Edit(
        changes,
        Option.unless(card.several)(
          itemAt(to.file, made(text, changes), at)
        )
      )
    }

  /** Another `arg` as the card's argument `index`, or as that of one of its
    * options ([[CardCall.options]]), all else left as it is.
    */
  def set(
      text: String,
      item: Item,
      option: Option[Int],
      index: Int,
      arg: NewCard.Arg,
      ownComponents: Boolean
  ): Either[String, Edit] =
    for {
      module <- parsed(text)
      card <- placed(module, text, item)
      old <- CardCall
        .arguments(card.card, option)
        .lift(index)
        .toRight("It is not given that.")
    } yield {
      val names = NewCard.Names(item.file, text, module, ownComponents)
      card.changed(
        names.importing(names.neededBy(arg)),
        Change(start(old), end(old), names.arg(arg))
      )
    }

  /** `.icon(…)` called on the card, after what is. */
  def option(
      text: String,
      item: Item,
      name: String,
      takes: List[NewCard.Arg],
      ownComponents: Boolean
  ): Either[String, Edit] =
    for {
      module <- parsed(text)
      card <- placed(module, text, item)
      chain <- CardCall
        .chainOf(card.card)
        .toRight("It is made by no function, so nothing can be called on it.")
    } yield {
      val names = NewCard.Names(item.file, text, module, ownComponents)
      val call = takes
        .map(names.arg)
        .mkString(s".${PklDump.tick(name)}(", ", ", ")")
      // On a line of its own where the last one is.
      val apart = CardCall
        .calledOn(chain)
        .map(on => text.substring(end(on), end(chain)))
        .flatMap(NewLine.findPrefixOf(_))
        .getOrElse("")
      card.changed(
        names.importing(takes.flatMap(names.neededBy)),
        Change(end(chain), end(chain), apart + call)
      )
    }

  private def made(text: String, changes: List[Change]): String =
    changes.foldRight(text)((c, t) => t.patch(c.from, c.insert, c.to - c.from))

  private def within(node: Node, outer: Node): Boolean =
    start(node) >= start(outer) && end(node) <= end(outer)

  private def parsed(text: String): Either[String, Node] =
    try Right(new GenericParser().parseModule(text))
    catch {
      case _: GenericParserError | _: ParserError =>
        Left("The file has text that is not finished.")
    }

  private def placed(
      module: Node,
      text: String,
      item: Item
  ): Either[String, InList] =
    pathTo(module, item) match {
      case card :: list :: around =>
        madeOften(list :: around, text)
          .toLeft(InList(text, item.file, list, card))
      case _ => Left("It is no item of a list.")
    }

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
              "It is written in a loop, so a change of it is one in every round."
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
    s"It is written in $which, so a change of it is one wherever that is used."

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

  /** The `{ … }` that holds a card's own cards: of `c.row(new { … })`, or of
    * the `children` in `(c.row) { children { … } }`, whatever is called on it.
    */
  private def holds(card: Node, text: String): Option[Node] = {
    def child(of: Node, kind: NodeType) = Option(of.findChildByType(kind))
    def ofCards(body: Node): Boolean =
      child(body, NodeType.OBJECT_MEMBER_ELEMENTS).forall(
        _.children.asScala.forall(n =>
          isItem(n) || isComment(n) || n.`type` == NodeType.SEMICOLON
        )
      )
    def listing(made: Node): Boolean =
      child(made, NodeType.NEW_HEADER).exists(h =>
        Set("new", "new Listing")(
          text.substring(start(h), end(h)).takeWhile(_ != '<').trim
        )
      )
    def argument(call: Node): Option[Node] =
      for {
        args <- child(call, NodeType.ARGUMENT_LIST)
        all <- child(args, NodeType.ARGUMENT_LIST_ELEMENTS)
        last <- all.children.asScala
          .filter(_.`type` == NodeType.NEW_EXPR)
          .lastOption
        body <- child(last, NodeType.OBJECT_BODY)
        if listing(last) && ofCards(body)
      } yield body
    def children(amended: Node): Option[Node] =
      for {
        body <- child(amended, NodeType.OBJECT_BODY)
        members <- child(body, NodeType.OBJECT_MEMBER_ELEMENTS)
        own <- members.children.asScala.find(m =>
          m.`type` == NodeType.OBJECT_PROPERTY &&
            child(m, NodeType.OBJECT_PROPERTY_HEADER)
              .exists(h => text.substring(start(h), end(h)) == "children")
        )
        cards <- child(own, NodeType.OBJECT_BODY)
        if ofCards(cards)
      } yield cards
    def in(node: Node): Option[Node] = {
      val parts = node.children.asScala.toList.filterNot(isComment)
      node.`type` match {
        case NodeType.OBJECT_ELEMENT | NodeType.NON_NULL_EXPR =>
          parts.headOption.flatMap(in)
        case NodeType.PARENTHESIZED_EXPR =>
          parts.drop(1).headOption.flatMap(in)
        case NodeType.AMENDS_EXPR =>
          children(node).orElse(parts.headOption.flatMap(in))
        case NodeType.UNQUALIFIED_ACCESS_EXPR => argument(node)
        // `c.row(…)`, and not what is called on it.
        case NodeType.QUALIFIED_ACCESS_EXPR =>
          if (parts.headOption.exists(CardCall.calls))
            parts.headOption.flatMap(in)
          else parts.lastOption.flatMap(argument)
        case _ => None
      }
    }
    in(card)
  }

  private def itemAt(file: String, text: String, at: Int): Item =
    Item(
      file,
      text.iterator.take(at).count(_ == '\n') + 1,
      at - text.lastIndexOf('\n', at - 1)
    )

  /** `start`: where in what is put the card itself starts. */
  private final case class Put(at: Change, start: Int)

  /** A card's text, as if it stood at the start of a line, and where in it the
    * card itself starts: below what is written about it.
    */
  private[build] final case class Taken(text: String, start: Int) {

    /** At `indent`. A text of several lines has an indentation of its own. */
    def at(indent: String): Taken =
      if (text.contains("\"\"\"")) this
      else {
        val lines = text.split("\n", -1).nn.toList
        def on(l: String) = if (l.isBlank) l else indent + l
        Taken(
          (lines.take(1) ++ lines.drop(1).map(on)).mkString("\n"),
          start + indent.length * text.take(start).count(_ == '\n')
        )
      }
  }

  private val LineEnd = """[ \t]*(//.*)?(?=\r?\n|\z)""".r
  private val AfterItem = """[ \t]*;?[ \t]*(//.*)?\r?""".r
  private val NewLine = """\s*\n\s*(?=\.)""".r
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

    def can: Can = {
      val here = items.indexWhere(_ eq card)
      Can(
        up = items.lift(here - 1).map(swapped(_, card)),
        down = items.lift(here + 1).map(swapped(card, _)),
        remove = Some(Edit(List(cut), None)),
        after = true,
        inside = holds(card, text).isDefined,
        why = Option.when(items.sizeIs == 1)("It is the only one in its list.")
      )
    }

    /** `change` in the card, with the `imports` it needs. */
    def changed(imports: Option[Change], change: Change): Edit = {
      val changes = imports.toList :+ change
      val at = start(card) + imports.fold(0)(_.insert.length)
      Edit(changes, Some(itemAt(file, made(text, changes), at)))
    }

    def without(option: CardCall.Written): Edit = {
      val changes = option match {
        case CardCall.Written.Called(access) =>
          val before = access.children.asScala
            .takeWhile(_.`type` != NodeType.OPERATOR)
            .last
          val rest = text.substring(end(access), lineEndAfter(end(access)))
          val from =
            // Else the comment would take in the rest of the line.
            if (before.`type` == NodeType.LINE_COMMENT && !rest.isBlank)
              lineEndAfter(end(before)) + 1
            else end(before)
          List(Change(from, end(access), ""))
        case CardCall.Written.InBraces(amended, member) =>
          val before = amended.children.asScala.head
          CardCall
            .listOf(amended)
            .filter(_ => CardCall.membersOf(amended).sizeIs > 1) match {
            case Some(braces) => List(InList(text, file, braces, member).cut)
            case None         =>
              val more =
                text.substring(end(amended)).stripLeading.startsWith("{")
              before.children.asScala.toList match {
                // Its parentheses were there for the braces.
                case List(_, inner, _)
                    if before.`type` == NodeType.PARENTHESIZED_EXPR && !more =>
                  List(
                    Change(start(before), start(inner), ""),
                    Change(end(inner), end(amended), "")
                  )
                case _ => List(Change(end(before), end(amended), ""))
              }
          }
      }
      Edit(changes, Some(itemAt(file, made(text, changes), start(card))))
    }

    /** With what is about it, and the space or the `;` that set it apart. */
    def cut: Change = {
      val (from, to) =
        (withComments(card), endOf(card) + lineEnd(card).fold(0)(_.length))
      val lineStart = text.lastIndexOf('\n', from - 1) + 1
      val after = text.substring(to, lineEndAfter(to))
      val before = text.substring(lineStart, from)
      if (before.isBlank && (after.isBlank || after.trim == ";"))
        wholeLines(lineStart, lineEndAfter(to) + 1)
      else {
        // Its neighbour's too, so any comment on the line stays.
        val end = endOf(card)
        val rest = text.substring(end, lineEndAfter(end))
        val next = rest.indexWhere(c => !" \t;".contains(c))
        if (next >= 0 && rest.charAt(next) != '}')
          Change(start(card), end + next, "")
        else {
          val kept = text
            .take(start(card))
            .reverse
            .dropWhile(" \t;".contains(_))
            .length
          Change(kept, end, "")
        }
      }
    }

    /** What [[cut]] takes out, but for what set it apart. */
    def taken: Taken = {
      val from = withComments(card)
      val to = endOf(card) + lineEnd(card).fold(0)(_.length)
      val indent = indentOf(from)
      val whole = text.substring(from, to)
      val lines = whole.split("\n", -1).nn.toList
      val bare =
        if (whole.contains("\"\"\"")) whole
        else
          (lines.take(1) ++ lines.drop(1).map(_.stripPrefix(indent)))
            .mkString("\n")
      val above = whole.take(start(card) - from)
      val gone =
        if (bare == whole) 0 else indent.length * above.count(_ == '\n')
      Taken(bare, above.length - gone)
    }

    def put(what: Taken, where: Where): Either[String, Put] = where match {
      case Where.After  => Right(putAfter(what))
      case Where.Inside =>
        holds(card, text)
          .toRight("It holds no cards of its own.")
          .map(body =>
            Option(body.findChildByType(NodeType.OBJECT_MEMBER_ELEMENTS))
              .flatMap(all =>
                all.children.asScala
                  .filter(isItem)
                  .lastOption
                  .map(InList(text, file, all, _).putAfter(what))
              )
              .getOrElse(putFirst(what, body))
          )
    }

    private def putAfter(what: Taken): Put = {
      val end = endOf(card)
      val rest = text.substring(end, lineEndAfter(end))
      if (startsLine(card) && AfterItem.matches(rest)) {
        val at = end + rest.stripTrailing.length
        val indent = indentOf(start(card))
        val lines = what.at(indent)
        val before = "\n" + indent
        Put(Change(at, at, before + lines.text), before.length + lines.start)
      } else {
        val lines = what.at(indentOf(end))
        // Else a comment it ends in would take in the rest of the line.
        val after =
          if (lines.text.contains("//") && !rest.isBlank) "\n" else ""
        Put(Change(end, end, "; " + lines.text + after), 2 + lines.start)
      }
    }

    private def putFirst(what: Taken, body: Node): Put = {
      val (open, close) = (start(body) + 1, end(body) - 1)
      val outer = indentOf(open)
      val indent = outer + "  "
      val lines = what.at(indent)
      val from = open + text.substring(open, close).stripTrailing.length
      val before = "\n" + indent
      Put(
        Change(from, close, before + lines.text + "\n" + outer),
        before.length + lines.start
      )
    }

    /** Of the line `at` is on. */
    private def indentOf(at: Int): String =
      text
        .substring(text.lastIndexOf('\n', at - 1) + 1)
        .takeWhile(c => c == ' ' || c == '\t')

    /** One blank line is enough where there would be two. */
    private def wholeLines(from: Int, to: Int): Change = {
      val above = text.take(from).stripTrailing
      val blankAbove = text.substring(above.length, from).count(_ == '\n') > 1
      val next = lineEndAfter(to)
      val end =
        if (
          (blankAbove || above.endsWith("{")) && next < text.length &&
          text.substring(to, next).isBlank
        ) next + 1
        else to
      Change(from, end, "")
    }

    private def lineEndAfter(at: Int): Int =
      text.indexOf('\n', at) match {
        case -1  => text.length
        case eol => eol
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
      Edit(
        List(Change(a.from, b.to, insert)),
        Some(itemAt(file, text.take(a.from) + insert, at))
      )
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
  }

  private final case class Span(from: Int, to: Int)
}
