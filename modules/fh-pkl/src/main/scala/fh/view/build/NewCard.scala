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

    /** What a function gives, as a tap: `from` and `name` as a [[NewCard]]'s.
      */
    case Call(from: String, name: String, takes: List[Arg])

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
        case "call"   =>
          for {
            from <- c.get[String]("from")
            name <- c.get[String]("name")
            takes <- c.get[List[Arg]]("takes")
          } yield Call(from, name, takes)
        case "cards" => Right(Cards)
        case other   =>
          Left(io.circe.DecodingFailure(s"no argument '$other'", c.history))
      }
    }

    given Encoder[Arg] = {
      def of[A: Encoder](kind: String, value: A) =
        Json.obj("kind" -> kind.asJson, "value" -> value.asJson)
      {
        case Entity(key)             => of("entity", key)
        case Area(key)               => of("area", key)
        case Floor(key)              => of("floor", key)
        case Text(value)             => of("text", value)
        case Number(value)           => of("number", value)
        case Switch(on)              => of("switch", on)
        case Call(from, name, takes) =>
          Json.obj(
            "kind" -> "call".asJson,
            "from" -> from.asJson,
            "name" -> name.asJson,
            "takes" -> takes.asJson
          )
        case Cards => Json.obj("kind" -> "cards".asJson)
      }
    }
  }

  /** `card` as `file` writes it, and the imports it has to have first. */
  private[build] final case class Written(
      text: String,
      imports: Option[CardEdits.Change]
  )

  private[build] def write(card: NewCard, names: Names): Written = {
    val call = Arg.Call(card.from, card.name, card.takes)
    Written(
      (if (card.several) "..." else "") + names.arg(call),
      names.importing(names.neededBy(call))
    )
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
    private val has = importsOf(module, text)
    // An import with no name of its own has one all the same.
    private val taken = identifiers(module, text) ++ has.map(_._2)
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
    private def own(from: String): Named =
      nameOf(List(path(from)), camel(from))

    /** What a module's functions are called on, none in the file itself. */
    private def calledOn(from: String): Option[Named] =
      if (from == file) None
      else Some(if (from == Library) library else own(from))

    private def home(in: String, key: String) =
      s"${dump.name}.$in.${PklDump.tick(key)}"

    def arg(of: Arg): String = of match {
      case Arg.Entity(key)             => home("entities", key)
      case Arg.Area(key)               => home("areas", key)
      case Arg.Floor(key)              => home("floors", key)
      case Arg.Text(value)             => PklDump.pklString(value)
      case Arg.Number(value)           => value.bigDecimal.toPlainString.nn
      case Arg.Switch(on)              => on.toString
      case Arg.Call(from, name, takes) =>
        calledOn(from).fold("")(_.name + ".") +
          name.split('.').map(PklDump.tick).mkString(".") +
          takes.map(arg).mkString("(", ", ", ")")
      case Arg.Cards => "new {}"
    }

    def neededBy(arg: Arg): List[Named] = arg match {
      case _: (Arg.Entity | Arg.Area | Arg.Floor) => List(dump)
      case Arg.Call(from, _, takes)               =>
        calledOn(from).toList ++ takes.flatMap(neededBy)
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
