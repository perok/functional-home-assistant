package fh.view.build

import io.circe.Codec
import org.pkl.core.ast.member.ObjectMember
import org.pkl.core.{Evaluator, EvaluatorImpl, ModuleSource}
import org.pkl.core.runtime.{
  Identifier,
  VmCollection,
  VmListing,
  VmMap,
  VmObject,
  VmTyped
}

import java.net.URI
import java.util.{ArrayDeque, IdentityHashMap}
import java.util.function.Function as JFunction

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Where the author wrote each card of an evaluated site, for the editor, by
  * the card's path in the site's JSON (`islands/home/root/…`), and by
  * `islands/home` the file that island is, where it is one. A card not in it
  * was made by the one around it: a slider's head, a set's member.
  *
  * Pkl keeps every position for its error messages and offers none of them:
  * they are read out of its internals, one private method among them, which any
  * release of it may change. So this is asked after the JSON is made and
  * answers nothing where Pkl is not as it was; `CardPlacesSuite` is what tells.
  */
object CardPlaces {

  /** `file` as the editor lists it. `text` is its line as it was evaluated,
    * unindented, for finding it again in a text edited since. `item` is where
    * it stands in a list the author wrote, which for one given a name first is
    * not where it is made; none where that is no list, or several.
    */
  final case class Place(
      file: String,
      line: Int,
      text: String,
      item: Option[Item] = None
  ) derives Codec.AsObject

  /** The first character of an item of a list, both counted from 1. */
  final case class Item(file: String, line: Int, column: Int)
      derives Codec.AsObject,
        CanEqual

  type Places = Map[String, Place]

  val IslandsKey: String = "islands"

  /** Of what is at `path` in the island `slug`. */
  def keyOf(slug: String, path: List[String]): String =
    (IslandsKey :: slug :: path).mkString(Separator)

  /** The file the island `slug` is, where it is one. */
  def fileOf(places: Places, slug: String): Option[String] =
    places.get(keyOf(slug, Nil)).map(_.file)

  def without(places: Places, slug: String): Places =
    places.filterNot((at, _) =>
      at == keyOf(slug, Nil) || at.startsWith(keyOf(slug, List("")))
    )

  private val Separator = "/"

  /** `source` is one `evaluator` has evaluated: it answers with that module. */
  private[build] def of(
      evaluator: Evaluator,
      source: ModuleSource,
      dashboardsDir: os.Path
  ): Places =
    try {
      val ask = classOf[EvaluatorImpl].getDeclaredMethod(
        "doEvaluate",
        classOf[ModuleSource],
        classOf[JFunction[?, ?]]
      )
      ask.setAccessible(true)
      var places: Places = Map.empty
      val read: JFunction[VmTyped, Unit] = site =>
        places = new Walk(dashboardsDir).of(site)
      val _ = ask.invoke(evaluator, source, read)
      places
    } catch {
      // `LinkageError`: a class or a method that is gone.
      case NonFatal(_) | _: LinkageError => Map.empty
    }

  private final class Walk(dashboardsDir: os.Path) {
    // Every card's class has it, and no module, which has a `card` too.
    private val cardDef = Identifier.get("cardDef")
    private val default = Identifier.get("default")
    // `output.value`, which is what the JSON is of.
    private val rendered = List("output", "value").map(Identifier.get)
    private val workspace = dashboardsDir.toNIO.toUri
    private val generated = s"$workspace.fh/"

    /** The member of the workspace's sources each card is the value of. */
    private val written = new IdentityHashMap[VmObject, ObjectMember]

    /** The items of the author's lists that are that card. */
    private val items = new IdentityHashMap[VmObject, Set[Item]]

    def of(site: VmTyped): Places = {
      findWritten(site)
      val places = Map.newBuilder[String, Place]
      def at(path: String, v: Any): Unit = {
        v match {
          case c: VmTyped if isCard(c) =>
            writtenAs(c).foreach((card, m) =>
              places += path -> placeOf(m).copy(item =
                Option(items.get(card))
                  .filter(_.size == 1)
                  .flatMap(_.headOption)
              )
            )
          case m: VmTyped if m.isModuleObject =>
            fileIn(m.getModuleInfo.getModuleKey.getUri)
              .foreach(file => places += path -> Place(file, 1, ""))
          case _ => ()
        }
        shown(v).foreach((name, part) =>
          at(if (path.isEmpty) name else s"$path$Separator$name", part)
        )
      }
      rendered
        .foldLeft(Option[Any](site)) {
          case (Some(o: VmObject), name) => Option(o.getCachedValue(name))
          case _                         => None
        }
        .foreach(at("", _))
      places.result()
    }

    /** Over all that was evaluated, hidden or not: a card's `children` are
      * hidden, and the JSON has them in its slots.
      */
    private def findWritten(site: VmObject): Unit = {
      val seen = new IdentityHashMap[Any, Boolean]
      val left = new ArrayDeque[Any]
      left.push(site)
      while (!left.isEmpty) {
        val v = left.pop()
        if (holds(v) && !seen.containsKey(v)) {
          val _ = seen.put(v, true)
          v match {
            case o: VmObject =>
              Option(o.getParent).foreach(left.push)
              argumentsOf(o).foreach(left.push)
            case _ => ()
          }
          members(v).foreach { (_, member, part) =>
            (member, part) match {
              case (Some(m), c: VmTyped) if isCard(c) && isAuthors(m) =>
                // One given a name and placed by it is where it is made: the
                // longer text of the two.
                val _ =
                  written.merge(c, m, (a, b) => if (longer(b, a)) b else a)
                if (m.isElement) {
                  val _ = items.merge(c, Set(itemOf(m)), _ ++ _)
                }
              case _ => ()
            }
            left.push(part)
          }
        }
      }
    }

    /** The lists of the call that made `o`: `.end(new { … })` spreads its own
      * over the card's, and the result has none of the author's members.
      */
    private def argumentsOf(o: VmObject): Iterator[VmListing] =
      Option(o.getEnclosingFrame).iterator
        .flatMap(_.getArguments.iterator)
        .collect { case l: VmListing => l }

    /** Its own, else that of the card it amends: the library amends the
      * author's to place it.
      */
    private def writtenAs(card: VmObject): Option[(VmObject, ObjectMember)] =
      Option(written.get(card))
        .map(card -> _)
        .orElse(Option(card.getParent).flatMap(writtenAs))

    private def shown(v: Any): Iterator[(String, Any)] = v match {
      case t: VmTyped =>
        members(t).collect {
          case (key, Some(m), part)
              if !m.isLocalOrExternalOrHidden &&
                !t.getVmClass.isHiddenProperty(key) =>
            key.toString -> part
        }
      // A listing's `default` is a member too.
      case _ =>
        members(v).collect {
          case (key, _, part) if key != default => key.toString -> part
        }
    }

    private def holds(v: Any): Boolean = v match {
      case _: VmObject | _: VmMap | _: VmCollection => true
      case _                                        => false
    }

    /** What `v` holds that was evaluated, by its key, with the text it is from.
      */
    private def members(
        v: Any
    ): Iterator[(Any, Option[ObjectMember], Any)] = v match {
      case o: VmObject =>
        val found =
          mutable.LinkedHashMap.empty[Any, (Any, Option[ObjectMember], Any)]
        def add(key: Any, member: ObjectMember, part: Any): Unit =
          if (holds(part)) found.update(key, (key, Some(member), part))
        // What it amends comes first, so the last of a name is the one it has.
        val _ = o.iterateMembers { (key, member) =>
          add(key, member, o.getCachedValue(key))
          true
        }
        // Not among those: a `local` and an import, kept under the member.
        val own = o.getMembers.getEntries
        while (own.advance())
          if (own.getValue.isLocal)
            add(own.getKey, own.getValue, o.getCachedValue(own.getValue))
        found.valuesIterator
      case m: VmMap =>
        m.iterator.asScala.map(e => (e.getKey, None, e.getValue))
      case c: VmCollection =>
        c.iterator.asScala.zipWithIndex.map((part, i) => (i, None, part))
      case _ => Iterator.empty
    }

    private def isCard(o: VmTyped): Boolean = o.getVmClass.hasProperty(cardDef)

    private def isAuthors(m: ObjectMember): Boolean = {
      val uri = uriOf(m)
      uri.startsWith(workspace.toString) && !uri.startsWith(generated)
    }

    private def uriOf(m: ObjectMember): String =
      m.getSourceSection.getSource.getURI.toString

    private def longer(a: ObjectMember, b: ObjectMember): Boolean =
      a.getSourceSection.getCharLength > b.getSourceSection.getCharLength

    private def fileIn(uri: URI): Option[String] =
      Option
        .when(uri.getScheme == "file")(PklBuild.fileOf(uri))
        .filter(_.startsWith(dashboardsDir))
        .map(_.relativeTo(dashboardsDir).toString)

    private def placeOf(m: ObjectMember): Place = {
      val line = m.getHeaderSection.getStartLine
      Place(
        fileOf(m),
        line,
        m.getSourceSection.getSource.getCharacters(line).toString.trim
      )
    }

    private def itemOf(m: ObjectMember): Item = {
      val at = m.getSourceSection
      Item(fileOf(m), at.getStartLine, at.getStartColumn)
    }

    private def fileOf(m: ObjectMember): String =
      PklBuild
        .fileOf(m.getSourceSection.getSource.getURI)
        .relativeTo(dashboardsDir)
        .toString
  }
}
