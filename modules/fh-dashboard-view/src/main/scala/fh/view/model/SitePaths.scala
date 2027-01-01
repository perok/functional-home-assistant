package fh.view.model

import cats.data.NonEmptyList
import cats.syntax.all.*
import io.circe.derivation.ConfiguredDecoder

/** Which islands stand in which, so what each path shows.
  *
  * @param holes
  *   what an island's `c.islands` can show, by the island's name; the site's
  *   own under [[SitePaths.Site]]. An island without one holds none.
  * @param rooted
  *   whether the site's own island is round every page. Not while no site has
  *   evaluated.
  * @param beside
  *   the pages of the add-on's own site, which a link may go to and whose first
  *   key is no island's of this one
  */
final case class SitePaths(
    holes: Map[String, SitePaths.Hole],
    rooted: Boolean = false,
    beside: List[PagePath] = Nil
) derives CanEqual:
  import SitePaths.*

  /** What `path` shows: the islands it names, and below them the ones shown by
    * default. `None` where a key names none, or there is nothing to show.
    */
  def at(path: PagePath): Option[Place] =
    def down(in: String, keys: List[String]): Option[List[(String, String)]] =
      holes.get(in) match
        case None       => Option.when(keys.isEmpty)(Nil)
        case Some(hole) =>
          keys.headOption
            .orElse(hole.default)
            .fold(Some(Nil))(key =>
              hole.islands
                .get(key)
                .flatMap(name => down(name, keys.drop(1)).map((key, name) :: _))
            )
    down(Site, path.keys).flatMap(way =>
      NonEmptyList
        .fromList(Option.when(rooted)(Site).toList ++ way.map(_._2))
        .map(Place(PagePath(way.map(_._1)), _))
    )

  def leadsTo(path: PagePath): Boolean =
    at(path).isDefined || beside.contains(path)

  /** Why `name` cannot be the key of an island among the site's own. */
  def taken(name: String): Option[String] =
    Option.when(beside.exists(_.keys.headOption.contains(name)))(
      s"the key '$name' is the add-on's own, for its pages at d/$name — give " +
        "the island another"
    )

  /** Every path there is, the default page's first. One that stops where a hole
    * has a default shows what the longer path does.
    */
  lazy val all: List[(PagePath, Place)] =
    def below(in: String, keys: List[String]): List[PagePath] =
      PagePath(keys) :: holes
        .get(in)
        .toList
        .flatMap(
          _.islands.toList
            .sortBy(_._1)
            .flatMap((k, name) => below(name, keys :+ k))
        )
    below(Site, Nil).flatMap(p => at(p).map(p -> _))

  /** Every page, once. */
  lazy val pages: List[Place] = all.map(_._2).distinct

  /** With only what is `served`, and what of it stands nowhere (pushed alone)
    * among the site's own, by its name.
    */
  def of(served: Set[String]): SitePaths =
    def only(hole: Hole, more: Map[String, String] = Map.empty) =
      val islands = more ++ hole.islands.filter((_, name) => served(name))
      Hole(islands, hole.default.filter(islands.contains))
    val inside = holes.collect {
      case (in, hole) if served(in) => in -> only(hole)
    }
    val site = holes.getOrElse(Site, Hole.empty)
    val placed =
      (site.islands.values ++ inside.values.flatMap(_.islands.values)).toSet
    val loose = (served -- placed - Site).map(n => n -> n).toMap
    copy(
      inside.updated(Site, only(site, loose).defaulting),
      rooted = served(Site)
    )

object SitePaths:

  /** The site itself among the [[SitePaths.holes]]. */
  val Site: String = Dashboard.RootSlug

  /** What can stand in one island: a name by its key, and the key shown where
    * the path names none; without one, nothing is.
    */
  final case class Hole(islands: Map[String, String], default: Option[String])
      derives CanEqual,
        ConfiguredDecoder:

    /** The site always shows something. */
    private[SitePaths] def defaulting: Hole =
      copy(default =
        default
          .orElse(Option.when(islands.contains(DefaultKey))(DefaultKey))
          .orElse(islands.keys.minOption)
      )

  object Hole:
    val empty: Hole = Hole(Map.empty, None)

  /** One page: its path, written out to the last island, and their names,
    * outermost first.
    */
  final case class Place(path: PagePath, islands: NonEmptyList[String])
      derives CanEqual

  /** `holes` by the island each is in. Refused where an island is inside
    * itself, whose pages would have no end, or is where a page of `beside` is.
    */
  def from(
      holes: Map[String, Hole],
      beside: List[PagePath]
  ): Either[String, SitePaths] =
    def again(name: String, around: List[String]): Option[String] =
      if (around.contains(name)) Some(name)
      else
        holes
          .get(name)
          .toList
          .flatMap(_.islands.values.toList.distinct)
          .collectFirstSome(again(_, name :: around))
    val paths = SitePaths(
      holes.updatedWith(Site)(_.map(_.defaulting)),
      rooted = true,
      beside
    )
    holes.keys.toList.sorted
      .collectFirstSome(again(_, Nil))
      .map(name => s"the island '$name' is inside itself")
      .orElse(
        holes
          .get(Site)
          .flatMap(_.islands.keys.toList.sorted.collectFirstSome(paths.taken))
      )
      .toLeft(paths)

  /** Every island among the site's own, `default` shown at `/`. */
  def flat(default: Option[String]): SitePaths =
    SitePaths(Map(Site -> Hole(Map.empty, default)))

  /** Also the name a boot with nothing to serve registers its failure under. */
  val DefaultKey: String = "dashboard"
