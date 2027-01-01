package fh.view.build

import io.circe.syntax.*
import io.circe.{Decoder, Encoder, HCursor, Json}
import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*

import NewCard.*

/** A card yet to be written, as an author chose it from [[CardCatalogue]]:
  * `from` is the library's module or a file of the workspace, and `name` is
  * `climate.thermostat` where that has it in a module of its own.
  */
final case class NewCard(
    from: String,
    name: String,
    takes: List[Arg],
    several: Boolean
) derives Decoder

object NewCard {

  /** The library's, as a workspace imports it. */
  private[build] val Library = s"@${LibPackage.Name}/components.pkl"
  private[build] val Dump = s"@${DumpPackage.Name}/dump.pkl"

  /** The workspace's own, which amends the library's. */
  val OwnComponents: String = "components.pkl"

  enum Arg {
    case Entity(key: String)
    case Area(key: String)
    case Floor(key: String)
    case Text(value: String)
    case Number(value: BigDecimal)
    case Switch(on: Boolean)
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
        case "switch" => value[Boolean].map(Switch(_))
        case "toggle" => value[String].map(Toggle(_))
        case "open"   => value[String].map(Open(_))
        case "cards"  => Right(Cards)
        case other    =>
          Left(io.circe.DecodingFailure(s"no argument '$other'", c.history))
      }
    }

    given Encoder[Arg] = {
      def of[A: Encoder](kind: String, value: A) =
        Json.obj("kind" -> kind.asJson, "value" -> value.asJson)
      {
        case Entity(key)   => of("entity", key)
        case Area(key)     => of("area", key)
        case Floor(key)    => of("floor", key)
        case Text(value)   => of("text", value)
        case Number(value) => of("number", value)
        case Switch(on)    => of("switch", on)
        case Toggle(key)   => of("toggle", key)
        case Open(path)    => of("open", path)
        case Cards         => Json.obj("kind" -> "cards".asJson)
      }
    }
  }

  /** `card` as `file` writes it, and the imports it has to have first. */
  private[build] final case class Written(
      text: String,
      imports: Option[CardEdits.Change]
  )

  private[build] def write(card: NewCard, names: Names): Written = {
    val of =
      if (card.from == names.file) ""
      else if (card.from == Library) names.library.name + "."
      else names.own(card.from).name + "."
    val call = (if (card.several) "..." else "") + of +
      card.name.split('.').map(PklDump.tick).mkString(".") +
      card.takes.map(names.arg).mkString("(", ", ", ")")
    val own =
      if (card.from == Library) List(names.library)
      else if (card.from == names.file) Nil
      else List(names.own(card.from))
    Written(call, names.importing(own ++ card.takes.flatMap(names.neededBy)))
  }

  /** What a file calls a module, and the import that is missing for it. */
  private[build] final case class Named(name: String, missing: Option[String])
      derives CanEqual

  /** The names `file` has for the modules a card needs. `ownComponents`:
    * whether the workspace has [[OwnComponents]].
    */
  private[build] final class Names(
      val file: String,
      text: String,
      module: Node,
      ownComponents: Boolean
  ) {
    private val taken = identifiers(module, text)
    private val has = importsOf(module, text)
    private val here = os.sub / os.SubPath(file) / os.up
    private def path(of: String): String =
      os.SubPath(of).relativeTo(here).toString
    private val ownLibrary = path(OwnComponents)

    private def nameOf(uris: List[String], wanted: String): Named =
      has
        .collectFirst {
          case (uri, name) if uris.contains(uri) => Named(name, None)
        }
        .getOrElse {
          val free = LazyList
            .from(2)
            .map(n => s"$wanted$n")
            .prepended(wanted)
            .filterNot(taken)
            .head
          Named(
            PklDump.tick(free),
            Some(s"import ${PklDump.pklString(uris.head)} as $free")
          )
        }

    lazy val library: Named =
      nameOf(
        if (ownComponents) List(ownLibrary, Library)
        else List(Library, ownLibrary),
        "c"
      )
    private lazy val dump = nameOf(List(Dump), "dump")
    def own(from: String): Named = nameOf(List(path(from)), camel(from))

    private def home(in: String, key: String) =
      s"${dump.name}.$in.${PklDump.tick(key)}"

    def arg(of: Arg): String = of match {
      case Arg.Entity(key)   => home("entities", key)
      case Arg.Area(key)     => home("areas", key)
      case Arg.Floor(key)    => home("floors", key)
      case Arg.Text(value)   => PklDump.pklString(value)
      case Arg.Number(value) => value.bigDecimal.toPlainString.nn
      case Arg.Switch(on)    => on.toString
      case Arg.Toggle(key)   =>
        s"${library.name}.tap.toggle(${home("entities", key)})"
      case Arg.Open(path) =>
        s"${library.name}.view.navigate(${PklDump.pklString(path)})"
      case Arg.Cards => "new {}"
    }

    def neededBy(arg: Arg): List[Named] = arg match {
      case _: (Arg.Entity | Arg.Area | Arg.Floor) => List(dump)
      case _: Arg.Toggle                          => List(library, dump)
      case _: Arg.Open                            => List(library)
      case _: (Arg.Text | Arg.Number | Arg.Switch) | Arg.Cards => Nil
    }

    def importing(needed: List[Named]): Option[CardEdits.Change] = {
      // The library's first, then the home's, then the author's own.
      val lines = (List(library, dump).filter(needed.contains) ++ needed)
        .flatMap(_.missing)
        .distinct
      Option.when(lines.nonEmpty)(NewCard.importing(lines, text, module))
    }

    /** What `name` is of: the library, the dump, or a file of the workspace. */
    def moduleOf(name: String): Option[String] =
      has.collectFirst { case (uri, `name`) => uri }.flatMap {
        case Library | `ownLibrary`         => Some(Library)
        case Dump                           => Some(Dump)
        case uri if uri.contains(":")       => None
        case uri if "@/".contains(uri.head) => None
        case uri                            =>
          scala.util.Try((here / os.RelPath(uri)).toString).toOption
      }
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
