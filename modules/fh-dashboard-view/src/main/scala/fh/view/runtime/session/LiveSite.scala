package fh.view.runtime.session

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.kernel.Ref
import cats.syntax.all.*
import fh.view.runtime.decide.Shared
import fh.view.runtime.render.{Renderer, SiteFiles}
import fh.view.build.{CardPlaces, DashboardBuild, Minifier, PklDraft, Site}
import fh.view.FHError
import fh.view.model.{
  Access,
  Admission,
  Admits,
  Dashboard,
  NodeId,
  PagePath,
  Permission,
  Shown,
  SitePaths,
  Theme
}
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.Json

import LiveSite.*

/** A `Failed` dashboard stays registered and watched, is served as an error
  * page, and recovers on the next good reload.
  */
private[runtime] enum RendererState:
  case Ready(renderer: Renderer)
  case Failed(message: String)

  def rendererOf: Option[Renderer] = this match
    case Ready(r)  => Some(r)
    case Failed(_) => None

/** One slug's renderer and its doorbell. The doorbell counts rings: a frame
  * changing a key the renderer reads, or a swap. A session wakes on a ring and
  * reads the step's snapshot, so rings landing while it renders collapse into
  * one pull, and a frame the dashboard reads none of, which is most of a
  * house's traffic, wakes nobody.
  */
private[runtime] case class LiveSlug(
    slug: String,
    renderer: SignallingRef[IO, RendererState],
    doorbell: SignallingRef[IO, Long],
    // The number the serving renderer's marker was logged at
    // ([[SourceKey.Dashboard]]), beside that renderer: a page echoing an
    // older one was painted by another.
    marked: Ref[IO, Option[(Renderer.Stamp, Long)]],
    // The step's newest snapshot, set before it rings ([[Snapshots.stepFor]]).
    published: SignallingRef[IO, Option[Shared]]
) {

  /** Rings, so an idle session steps and meets the swap
    * ([[SessionSteps.swapAnswer]]).
    */
  def install(state: RendererState): IO[Unit] =
    renderer.set(state) *> doorbell.update(_ + 1)

  /** [[install]], unless an edit has replaced `old` already. Whole, though the
    * set stops the step that may be running it.
    */
  def replace(old: Renderer, state: RendererState): IO[Unit] =
    renderer
      .modify(now =>
        if (now.rendererOf.exists(_ eq old)) (state, true) else (now, false)
      )
      .flatMap(IO.whenA(_)(doorbell.update(_ + 1)))
      .uncancelable
}

/** What one page shows, outermost first: the root, then the islands on its
  * `path`, which is written out to the last of them. A [[PagePart]] each, at
  * its place here.
  */
private[runtime] final case class LivePage(
    path: PagePath,
    parts: NonEmptyList[LiveSlug]
) {
  def inner: LiveSlug = parts.last
  def slugs: NonEmptyList[String] = parts.map(_.slug)

  /** With the renderer each serves; `None` while one of them has failed. */
  def served: IO[Option[NonEmptyList[ServedPart]]] =
    parts
      .traverse(l => l.renderer.get.map(_.rendererOf.map(ServedPart(l, _))))
      .map(_.sequence)
}

private[runtime] final case class ServedPart(live: LiveSlug, renderer: Renderer)

private[runtime] object LiveSlug {
  def of(slug: String, state: RendererState): IO[LiveSlug] =
    SignallingRef[IO].of(state).flatMap(create(slug, _))

  def create(
      slug: String,
      renderer: SignallingRef[IO, RendererState]
  ): IO[LiveSlug] =
    (
      SignallingRef[IO].of(0L),
      Ref[IO].of(Option.empty[(Renderer.Stamp, Long)]),
      SignallingRef[IO].of(Option.empty[Shared])
    ).mapN(LiveSlug(slug, renderer, _, _, _))
}

/** The live counterpart of the entrypoint's islands (ADR 0021). [[changes]]
  * starts and stops the dashboard steps, so installing a slug is starting its
  * step. An evaluated site is diffed here ([[applySite]]), against the content
  * kept beside each slug, not by the caller.
  */
private[runtime] class LiveSite(
    served: SignallingRef[IO, Served],
    // For a dashboard pushed alone; `None` until an entrypoint has
    // evaluated.
    val defaults: Ref[IO, Option[Site.Defaults]],
    // Why the site on disk is not the one served ([[hold]]); `None` when it is.
    val held: SignallingRef[IO, Option[String]],
    linked: Ref[IO, SiteFiles],
    places: SignallingRef[IO, CardPlaces.Places],
    sources: Ref[IO, PklDraft.Sources]
) {

  private def entries: IO[Map[String, Entry]] = served.get.map(_.entries)

  def liveFor(slug: String): IO[Option[LiveSlug]] =
    entries.map(_.get(slug).map(_.live))

  /** What the page at `path` is made of. `None` where the path names no island.
    * One that failed is the page alone.
    */
  def pageOf(path: PagePath): IO[Option[LivePage]] =
    served.get.flatMap(s =>
      s.paths
        .at(path)
        .traverse(place =>
          place.islands
            .traverse { name =>
              val live = s.entries(name).live
              live.renderer.get.map(live -> _)
            }
            .map(parts =>
              LivePage(
                place.path,
                parts.find(_._2.rendererOf.isEmpty) match
                  case Some((failed, _)) => NonEmptyList.one(failed)
                  case None              => parts.map(_._1)
              )
            )
        )
    )

  /** Once `page`, open in a browser, has to be asked for again: its path shows
    * other islands, one of them is gone, or they admit others than when it
    * opened.
    */
  def moved(page: LivePage): Stream[IO, Unit] =
    served.discrete
      .find(!_.shows(page))
      .merge(
        page.parts
          .traverse[[A] =>> Signal[IO, A], RendererState](_.renderer)
          .map(_.traverse(_.rendererOf.map(_.validated)).map(rulesOf))
          .discrete
          .unNone
          .filterWithPrevious(_ != _)
          .drop(1)
      )
      .void

  /** Whom a request has to be let in by. Uncached, so a reload's access change
    * applies on the next one.
    */
  def admits(shown: Shown): IO[Admits] = shown match
    case Shown.Page(path) =>
      pagesAt(_.at(path).toList).map(
        _.headOption.fold(Permission.none.access)(ps =>
          Admission(List(rulesOf(ps)))
        )
      )
    case Shown.Island(name) => permissionFor(name).map(_.access)

  /** What anyone may do on one island (issue #89), wherever it is shown: who
    * may open a page it is on may press what it declares. So the root is
    * anybody's who may open some page.
    */
  def permissionFor(name: String): IO[Permission] =
    rendererFor(name).flatMap {
      // One that failed has a page with build diagnostics.
      case None    => IO.pure(Permission.none)
      case Some(r) =>
        pagesAt(_.pages).map(pages =>
          Permission(
            Admission(
              pages.filter(_.exists(_.dashboard.slug == name)).map(rulesOf)
            ),
            r.callOf
          )
        )
    }

  /** The parts of those of `places` that can be shown. */
  private def pagesAt(
      places: SitePaths => List[SitePaths.Place]
  ): IO[List[NonEmptyList[Dashboard.Validated]]] =
    (served.get, serving).mapN((s, built) =>
      places(s.paths).flatMap(_.islands.traverse(built.get))
    )

  def rendererFor(slug: String): IO[Option[Renderer]] =
    liveFor(slug).flatMap(
      _.traverse(_.renderer.get).map(_.flatMap(_.rendererOf))
    )

  /** The files a page of `r` links: every served island's, `r` with them where
    * an edit has just replaced it.
    */
  def filesFor(r: Renderer): IO[SiteFiles] =
    entries
      .flatMap(
        _.toList
          .sortBy(_._1)
          .traverseFilter((_, e) => e.live.renderer.get.map(_.rendererOf))
      )
      .flatMap(now =>
        linked.updateAndGet(
          _.over(if (now.exists(_ eq r)) now else r :: now)
        )
      )

  /** One of them by its name, of the versions kept. */
  def file(name: String): IO[Option[String]] =
    linked.get.map(_.content(name))

  /** [[PageWire.NavSignal]] for a page painted by `r`. */
  def navOf(r: Renderer): IO[Json] =
    navigable(r.reloadHash)
      .map(paths => Json.fromValues(paths.map(Json.fromString)))

  /** The islands, without the site's own. */
  def names: IO[List[String]] =
    entries.map(e => (e.keySet - Dashboard.RootSlug).toList.sorted)

  /** `path` written out to the last island it shows. */
  def written(path: PagePath): IO[Option[PagePath]] =
    served.get.map(_.paths.at(path).map(_.path))

  /** Every path a page can be at, but `/`. */
  def paths: IO[List[PagePath]] =
    served.get.map(_.paths.all.map(_._1).filter(_ != PagePath.default))

  /** What each slug serves now, so a reload validates only what changed. */
  def serving: IO[Map[String, Dashboard.Validated]] =
    entries.flatMap(built).map(_.collect { case (slug, Right(v)) => slug -> v })

  private def built(
      of: Map[String, Entry]
  ): IO[Map[String, Either[String, Dashboard.Validated]]] =
    of.toList
      .traverse((slug, e) =>
        e.live.renderer.get.map {
          case RendererState.Ready(r)    => slug -> Right(r.validated)
          case RendererState.Failed(why) => slug -> Left(why)
        }
      )
      .map(_.toMap)

  /** All of it as it is now, for a draft to differ from. */
  def taken: IO[Taken] =
    (
      served.get.flatMap(s => built(s.entries).tupleRight(s.paths)),
      places.get,
      sources.get
    ).mapN { case ((islands, paths), written, from) =>
      Taken(islands, paths, written, from)
    }

  /** [[taken]] as it is, and at each change of it. */
  def moves: Stream[IO, Unit] =
    states.void.merge(places.discrete.void)

  def live: IO[Map[String, LiveSlug]] =
    entries.map(_.view.mapValues(_.live).toMap)

  def changes: Stream[IO, Map[String, LiveSlug]] =
    served.discrete.map(_.entries.view.mapValues(_.live).toMap)

  /** The renderers serving, at each change: of the slug set, or of one slug's.
    */
  def renderers: Stream[IO, List[Renderer]] =
    states.map(_.flatMap(_.rendererOf))

  private def states: Stream[IO, List[RendererState]] =
    changes.switchMap { slugs =>
      NonEmptyList.fromList(slugs.values.toList) match {
        case None       => Stream.emit(Nil)
        case Some(live) =>
          live
            .traverse[[A] =>> Signal[IO, A], RendererState](_.renderer)
            .discrete
            .map(_.toList)
      }
    }

  /** Why the site on disk is not what is served whole: the edit [[held]], or
    * what a boot had no version of to serve instead.
    */
  def problem: Stream[IO, Option[String]] =
    held.discrete.switchMap {
      case None =>
        states.map(
          _.collect { case RendererState.Failed(why) => why }.distinct
            .reduceOption(_ + "\n" + _)
        )
      case why => Stream.emit(why)
    }.changes

  /** Where the author wrote the card `id`, or else the nearest around it, of
    * `slug`'s island or one it stands in; and which card that is.
    */
  def placeOf(
      slug: String,
      id: NodeId
  ): IO[Option[(NodeId, CardPlaces.Place)]] =
    placesNow.map(_(slug, id))

  /** [[placeOf]] as it is now, whatever is served later. */
  def placesNow: IO[LiveSite.PlaceOf] =
    (serving, places.get).mapN((served, written) =>
      (slug, id) =>
        (served.get(slug).map(slug -> _).iterator ++ served.iterator)
          .flatMap { (name, v) =>
            val index = v.dashboard.index
            index
              .ixsOf(id)
              .iterator
              .flatMap(ix =>
                Iterator.unfold(Option(ix))(_.map(at => at -> index.parent(at)))
              )
              .flatMap(ix =>
                written
                  .get(CardPlaces.keyOf(name, index.wirePath(ix)))
                  .map(index.id(ix) -> _)
              )
          }
          .nextOption()
    )

  /** The card that is `item` of a list the author wrote. */
  def cardAt(item: CardPlaces.Item): IO[Option[NodeId]] =
    (serving, places.get).mapN((served, written) =>
      served.iterator
        .flatMap { (name, v) =>
          val index = v.dashboard.index
          index.all.iterator
            .filter(ix =>
              written
                .get(CardPlaces.keyOf(name, index.wirePath(ix)))
                .exists(_.item.contains(item))
            )
            .map(index.id)
        }
        .nextOption()
    )

  /** What was pushed was written elsewhere. */
  def forgetPlaces(slug: String): IO[Unit] =
    places.update(
      CardPlaces.without(_, slug)
    )

  /** The entity set the upstream subscription is narrowed to ([[HaFeed]]).
    * Empty means nothing is owed, not "unfiltered" (that is `None` one layer
    * up).
    */
  def watchedEntities: Stream[IO, Set[String]] =
    renderers.map(_.foldMap(_.watchedEntities)).changes

  /** A slug the entrypoint owns keeps its origin, so the next reload restores
    * it; a new one is [[Origin.Pushed]], out of [[applySite]]'s reach.
    */
  def installPushed(slug: String, state: RendererState): IO[Unit] =
    LiveSlug.of(slug, state).flatMap { fresh =>
      served
        .modify { s =>
          s.entries.get(slug) match {
            case Some(existing) => (s, Some(existing.live))
            case None           =>
              (s.adding(slug -> Entry(fresh, Origin.Pushed)), None)
          }
        }
        .flatMap(_.traverse_(_.install(state)))
    }

  /** Which of the islands stands where, once `slug` is one of them. */
  def placesWith(slug: String): IO[SitePaths] =
    served.get.map(s => s.declared.of(s.entries.keySet + slug))

  /** Which of the islands stands where, from now on. */
  def place(paths: SitePaths): IO[Unit] =
    served.update(_.copy(declared = paths))

  /** Take the site's settings: a dashboard no reload rebuilds, a pushed one,
    * follows them too, or tightening the site's access would leave it open.
    */
  def settle(site: Site.Defaults, minifier: Minifier): IO[Unit] =
    defaults.set(Some(site)) *> serving.flatMap { live =>
      live.toList.sortBy(_._1).traverse_ { (slug, v) =>
        DashboardBuild
          .rejoin(v, site, minifier, live.values)
          .flatMap(now =>
            IO.unlessA(now eq v)(
              installPushed(slug, RendererState.Ready(Renderer(now)))
            )
          )
      }
    }

  /** Take an evaluated site whole, or not at all: one dashboard that does not
    * compile holds the edit back ([[hold]]), and `None` is answered. Else
    * install what is new or changed, leave the unchanged alone, and drop the
    * `FromSite` slugs the site no longer names.
    *
    * With nothing of the site compiled yet there is no version to keep, so each
    * dashboard is taken as it is, as a boot does.
    */
  def applySite(
      dashboards: List[(String, Either[String, Dashboard.Validated])],
      paths: SitePaths,
      written: CardPlaces.Places,
      from: PklDraft.Sources
  ): IO[Option[List[Change]]] =
    entries.flatMap { current =>
      val broken = dashboards.collect { case (slug, Left(why)) =>
        s"${Dashboard.called(slug)}: $why"
      }
      if (broken.nonEmpty && current.values.exists(_.compiled))
        hold(broken.mkString("\n")).as(None)
      else
        held.set(None) *> take(Taken(dashboards.toMap, paths, written, from))
          .map(Some(_))
    }

  /** Install what of `site` is new or changed, and drop what it does not name.
    */
  def take(site: Taken): IO[List[Change]] =
    entries.flatMap(current =>
      install(current, planSite(current, site.islands.toList), site.paths)
        // Last, or a draft would take what is served for what is on disk.
        <* sources.set(site.sources) <* places.set(site.places)
    )

  private def install(
      current: Map[String, Entry],
      plan: SitePlan,
      paths: SitePaths
  ): IO[List[Change]] =
    for {
      installs <- plan.installs.traverse { case (slug, result, change) =>
        val state = stateOf(result)
        val entry = Entry(_, Origin.FromSite(result.map(Content.of)))
        current.get(slug) match {
          case Some(existing) =>
            IO.pure((slug, entry(existing.live), state, change))
          case None =>
            LiveSlug
              .of(slug, state)
              .map(live => (slug, entry(live), state, change))
        }
      }
      // At once, so no page is found at a path naming what is not there.
      _ <- served.update(s =>
        Served(
          installs.foldLeft(s.entries -- plan.removals) {
            case (acc, (slug, e, _, _)) =>
              // A slug a concurrent push added keeps its live slug, rather than
              // having a fresh one swapped in under open connections.
              acc + (slug -> acc.get(slug).fold(e)(o => e.copy(live = o.live)))
          },
          paths
        )
      )
      _ <- installs.traverse_ { case (_, entry, state, _) =>
        entry.live.install(state)
      }
    } yield installs.map(_._4) ++
      plan.removals.toList.sorted.map(Change.Removed(_))

  /** The site on disk does not compile: what is served stays, membership and
    * settings included. A dashboard a broken boot left without a version shows
    * `message` instead of the one before it.
    */
  def hold(message: String): IO[Unit] =
    for {
      _ <- held.set(Some(message))
      current <- entries
      stale = current.collect {
        case (slug, Entry(live, Origin.FromSite(Left(was))))
            if was != message =>
          slug -> live
      }
      _ <- served.update(s =>
        s.adding(
          stale.keys.toList.flatMap(slug =>
            s.entries
              .get(slug)
              .map(e => slug -> e.copy(origin = Origin.FromSite(Left(message))))
          )*
        )
      )
      _ <- stale.values.toList
        .traverse_(_.install(RendererState.Failed(message)))
    } yield ()

  /** The page at `/`, written out. */
  def defaultPath: IO[PagePath] =
    served.get.map(
      _.paths
        .at(PagePath.default)
        .fold(PagePath(List(SitePaths.DefaultKey)))(_.path)
    )

  /** The pages whose head's unpatchable part is `head`, by URL. */
  def navigable(head: String): IO[List[String]] =
    served.get.flatMap { s =>
      s.entries.toList
        .filterA((_, e) =>
          e.live.renderer.get
            .map(_.rendererOf.exists(_.reloadHash == head))
        )
        .map(_.map(_._1).toSet)
        .map(same =>
          s.paths.all.collect {
            case (path, place) if same(place.islands.last) => path.url
          }.sorted
        )
    }
}

private[runtime] object LiveSite {

  /** Where a card of an island is written, by its id: the card that is. */
  type PlaceOf = (String, NodeId) => Option[(NodeId, CardPlaces.Place)]

  /** Everything served, by name, and which of it `declared` to stand in which:
    * one value, so a path never leads to what is not there.
    */
  final case class Served(entries: Map[String, Entry], declared: SitePaths) {

    /** What was pushed alone stands among the site's own. */
    lazy val paths: SitePaths = declared.of(entries.keySet)

    def adding(more: (String, Entry)*): Served = copy(entries = entries ++ more)

    /** Whether `page` is still what its path shows. */
    def shows(page: LivePage): Boolean =
      page.parts.forall(l => entries.get(l.slug).exists(_.live eq l)) &&
        paths
          .at(page.path)
          .exists(_.islands == page.slugs)
  }

  /** Every island, which stands in which, where their cards were written, and
    * the modules it was all evaluated from.
    */
  final case class Taken(
      islands: Map[String, Either[String, Dashboard.Validated]],
      paths: SitePaths,
      places: CardPlaces.Places,
      sources: PklDraft.Sources
  ) derives CanEqual

  /** What a page of `parts` asks of who opens it: each part's own rule, and the
    * site's where no island sets one. An island without one asks nothing more
    * than those around it, so a public one does not ask for a login by what it
    * shows.
    */
  def rulesOf(parts: NonEmptyList[Dashboard.Validated]): List[Access] =
    parts.toList.flatMap(_.dashboard.access) match {
      case Nil => List(parts.last.access)
      case set => set
    }

  /** Only a `FromSite` slug may be reclaimed by a reload (ADR 0010), and one
    * whose content is unchanged is not re-installed: a write rotates the log
    * and repaints every browser. The content is the model, not the renderer —
    * two evaluations of an unedited file give equal models, different
    * renderers.
    */
  enum Origin {
    case FromSite(content: Either[String, Content])
    case Pushed
  }

  /** What a reload compares: the model AND its resolved theme and rule, since
    * the site's are outside the model and can change on their own.
    */
  case class Content(
      dashboard: Dashboard,
      worn: Theme,
      access: Access
  )

  object Content {
    def of(validated: Dashboard.Validated): Content =
      Content(validated.dashboard, validated.worn, validated.access)
  }

  case class Entry(live: LiveSlug, origin: Origin) {

    /** A dashboard of the site, with a version to serve. */
    def compiled: Boolean = origin match {
      case Origin.FromSite(Right(_)) => true
      case _                         => false
    }
  }

  /** `Rebuilt` logs nothing: the reload's summary line covers it. */
  enum Change {
    case Added(slug: String, error: Option[String])
    case Broke(slug: String, error: String)
    case Recovered(slug: String)
    case Rebuilt(slug: String)
    case Removed(slug: String)

    def describe: (String, Option[String]) = this match {
      case Added(slug, None)      => (slug, Some(s"Dashboard '$slug' added"))
      case Added(slug, Some(err)) =>
        (slug, Some(s"Dashboard '$slug' added, but broken: $err"))
      case Broke(slug, err) =>
        (slug, Some(s"Dashboard '$slug' is now broken: $err"))
      case Recovered(slug) => (slug, Some(s"Dashboard '$slug' recovered"))
      case Rebuilt(slug)   => (slug, None)
      case Removed(slug)   =>
        (slug, Some(s"Dashboard '$slug' removed (no longer in the site)"))
    }
  }

  case class SitePlan(
      installs: List[(String, Either[String, Dashboard.Validated], Change)],
      removals: Set[String]
  )

  def planSite(
      current: Map[String, Entry],
      dashboards: List[(String, Either[String, Dashboard.Validated])]
  ): SitePlan = {
    // The root first, so an edit of it and of one in it repaints a page once.
    val sorted =
      dashboards.sortBy((slug, _) => (slug != Dashboard.RootSlug, slug))
    val installs = sorted.flatMap { case (slug, result) =>
      val content = result.map(Content.of)
      current.get(slug) match {
        case Some(Entry(_, Origin.FromSite(was))) if was == content => None
        case Some(Entry(_, Origin.FromSite(was)))                   =>
          Some(
            (
              slug,
              result,
              (was, content) match {
                case (Left(_), Right(_))  => Change.Recovered(slug)
                case (_, Left(message))   => Change.Broke(slug, message)
                case (Right(_), Right(_)) => Change.Rebuilt(slug)
              }
            )
          )
        case Some(Entry(_, Origin.Pushed)) =>
          Some((slug, result, Change.Rebuilt(slug)))
        case None =>
          Some((slug, result, Change.Added(slug, content.left.toOption)))
      }
    }
    val named = dashboards.map(_._1).toSet
    val removals = current.collect {
      case (slug, Entry(_, Origin.FromSite(_))) if !named.contains(slug) => slug
    }.toSet
    SitePlan(installs, removals)
  }

  def stateOf(
      result: Either[String, Dashboard.Validated]
  ): RendererState = result match {
    case Right(validated) =>
      RendererState.Ready(Renderer(validated))
    case Left(message) => RendererState.Failed(message)
  }

  def notServed(slug: String): FHError =
    FHError.notFound(s"no island '$slug' is being served")

  def of(
      renderers: Map[String, SignallingRef[IO, RendererState]],
      content: Map[String, Either[String, Content]],
      paths: SitePaths,
      defaults: Option[Site.Defaults],
      places: CardPlaces.Places = Map.empty,
      sources: PklDraft.Sources = Map.empty
  ): IO[LiveSite] =
    for {
      seeded <- renderers.toList
        .traverse { case (slug, r) =>
          LiveSlug
            .create(slug, r)
            .map(live =>
              slug -> Entry(
                live,
                // No seeded content: treated as pushed, so a reload installs
                // over it rather than reclaiming it blind.
                content.get(slug).fold(Origin.Pushed)(Origin.FromSite(_))
              )
            )
        }
        .map(_.toMap)
      served <- SignallingRef[IO].of(Served(seeded, paths))
      siteDefaults <- Ref[IO].of(defaults)
      held <- SignallingRef[IO].of(Option.empty[String])
      linked <- Ref[IO].of(SiteFiles.empty)
      written <- SignallingRef[IO].of(places)
      from <- Ref[IO].of(sources)
    } yield new LiveSite(served, siteDefaults, held, linked, written, from)
}
