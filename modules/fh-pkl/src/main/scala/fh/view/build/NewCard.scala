package fh.view.build

import io.circe.{Decoder, HCursor}
import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*

import NewCard.*

/** A card yet to be written, as an author chose it from [[CardCatalogue]]:
  * `from` is the library's module or a file of the workspace.
  */
final case class NewCard(
    from: String,
    name: String,
    takes: List[Arg],
    several: Boolean
) derives Decoder

object NewCard {

  /** The library's, as a workspace imports it. */
  private val Library = s"@${LibPackage.Name}/components.pkl"
  private val Dump = s"@${DumpPackage.Name}/dump.pkl"

  /** The workspace's own, which amends the library's. */
  val OwnComponents: String = "components.pkl"

  enum Arg {
    case Entity(key: String)
    case Area(key: String)
    case Floor(key: String)
    case Text(value: String)
    case Number(value: BigDecimal)
    case Toggle(key: String)
    case Open(path: String)

    /** A container's own, to be filled later. */
    case Cards
  }

  object Arg {
    given Decoder[Arg] = (c: HCursor) => {
      def value[A: Decoder] = c.get[A]("value")
      c.get[String]("kind").flatMap {
        case "entity" => value[String].map(Entity(_))
        case "area"   => value[String].map(Area(_))
        case "floor"  => value[String].map(Floor(_))
        case "text"   => value[String].map(Text(_))
        case "number" => value[BigDecimal].map(Number(_))
        case "toggle" => value[String].map(Toggle(_))
        case "open"   => value[String].map(Open(_))
        case "cards"  => Right(Cards)
        case other    =>
          Left(io.circe.DecodingFailure(s"no argument '$other'", c.history))
      }
    }
  }

  /** `card` as `file` writes it, and the imports it has to have first. */
  private[build] final case class Written(
      text: String,
      imports: Option[CardEdits.Change]
  )

  /** With the names `file` has for the modules it needs. `ownComponents`:
    * whether the workspace has [[OwnComponents]].
    */
  private[build] def write(
      card: NewCard,
      file: String,
      text: String,
      module: Node,
      ownComponents: Boolean
  ): Written = {
    val taken = identifiers(module, text)
    val has = importsOf(module, text)
    val here = os.sub / os.SubPath(file) / os.up
    def path(of: String): String = os.SubPath(of).relativeTo(here).toString
    val ownLibrary = path(OwnComponents)

    def nameOf(uris: List[String], wanted: String): (String, Option[String]) =
      has
        .collectFirst { case (uri, name) if uris.contains(uri) => name -> None }
        .getOrElse {
          val free = LazyList
            .from(2)
            .map(n => s"$wanted$n")
            .prepended(wanted)
            .filterNot(taken)
            .head
          val line = s"import ${PklDump.pklString(uris.head)} as $free"
          (PklDump.tick(free), Some(line))
        }

    lazy val library =
      nameOf(
        if (ownComponents) List(ownLibrary, Library)
        else List(Library, ownLibrary),
        "c"
      )
    lazy val dump = nameOf(List(Dump), "dump")
    lazy val own = nameOf(List(path(card.from)), camel(card.from))

    def home(in: String, key: String) =
      s"${dump._1}.$in.${PklDump.tick(key)}"
    val args = card.takes
      .map {
        case Arg.Entity(key)   => home("entities", key)
        case Arg.Area(key)     => home("areas", key)
        case Arg.Floor(key)    => home("floors", key)
        case Arg.Text(value)   => PklDump.pklString(value)
        case Arg.Number(value) => value.bigDecimal.toPlainString.nn
        case Arg.Toggle(key)   =>
          s"${library._1}.tap.toggle(${home("entities", key)})"
        case Arg.Open(path) =>
          s"${library._1}.view.navigate(${PklDump.pklString(path)})"
        case Arg.Cards => "new {}"
      }
      .mkString("(", ", ", ")")
    val of =
      if (card.from == file) ""
      else (if (card.from == Library) library else own)._1 + "."
    val call = (if (card.several) "..." else "") + of +
      PklDump.tick(card.name) + args

    val needsLibrary = card.from == Library || card.takes.exists {
      case _: (Arg.Toggle | Arg.Open) => true
      case _                          => false
    }
    val needsDump = card.takes.exists {
      case _: (Arg.Entity | Arg.Area | Arg.Floor | Arg.Toggle) => true
      case _                                                   => false
    }
    val needsOwn = card.from != Library && card.from != file
    val lines = List(
      Option.when(needsLibrary)(library),
      Option.when(needsDump)(dump),
      Option.when(needsOwn)(own)
    ).flatMap(_.flatMap(_._2))
    Written(call, Option.when(lines.nonEmpty)(importing(lines, text, module)))
  }

  /** After those there are, or after what the module says of itself. */
  private def importing(
      lines: List[String],
      text: String,
      module: Node
  ): CardEdits.Change = {
    def lineEnd(node: Node): Int = {
      val end = node.span.charIndex + node.span.length
      val eol = text.indexOf('\n', end)
      if (eol < 0) text.length
      else end + text.substring(end, eol).stripTrailing.length
    }
    val all = lines.mkString("\n")
    def child(kind: NodeType) = Option(module.findChildByType(kind))
    child(NodeType.IMPORT_LIST)
      .map(l => CardEdits.Change(lineEnd(l), lineEnd(l), "\n" + all))
      .orElse(
        child(NodeType.MODULE_DECLARATION)
          .map(d => CardEdits.Change(lineEnd(d), lineEnd(d), "\n\n" + all))
      )
      .getOrElse(CardEdits.Change(0, 0, all + "\n\n"))
  }

  /** Each import's address, and the name the file has it by. */
  private def importsOf(module: Node, text: String): List[(String, String)] =
    for {
      list <- Option(module.findChildByType(NodeType.IMPORT_LIST)).toList
      one <- list.children.asScala.toList
      if one.`type` == NodeType.IMPORT
      quoted <- Option(one.findChildByType(NodeType.STRING_CONSTANT)).toList
      uri = textOf(quoted, text).stripPrefix("\"").stripSuffix("\"")
    } yield uri -> Option(one.findChildByType(NodeType.IMPORT_ALIAS))
      .flatMap(a => Option(a.findChildByType(NodeType.IDENTIFIER)))
      .map(textOf(_, text))
      .getOrElse(PklDump.tick(uri.split('/').last.stripSuffix(".pkl")))

  private def identifiers(node: Node, text: String): Set[String] = {
    val own =
      if (node.`type` == NodeType.IDENTIFIER) Set(textOf(node, text))
      else Set.empty
    node.children.asScala.foldLeft(own)(_ ++ identifiers(_, text))
  }

  private def textOf(node: Node, text: String): String =
    text.substring(
      node.span.charIndex,
      node.span.charIndex + node.span.length
    )

  /** `floor-lights.pkl` as `floorLights`. */
  private def camel(file: String): String =
    file
      .split('/')
      .last
      .stripSuffix(".pkl")
      .split("[^\\p{L}\\p{N}]+")
      .filter(_.nonEmpty)
      .toList match {
      case first :: rest => first + rest.map(_.capitalize).mkString
      case Nil           => "own"
    }
}
