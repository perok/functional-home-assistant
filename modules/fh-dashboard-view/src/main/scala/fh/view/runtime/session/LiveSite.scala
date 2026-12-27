package fh.view.runtime.session

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.kernel.Ref
import cats.syntax.all.*
import fh.view.runtime.decide.Shared
import fh.view.runtime.render.{RenderCache, Renderer}
import fh.view.build.{DashboardBuild, Minifier, Site}
import fh.view.FHError
import fh.view.model.{Access, Admission, Theme, Dashboard, Permission}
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

/** One slug's renderer, its render cache and its doorbell. The doorbell counts
  * rings: a frame changing a key the renderer reads, or a swap. A session wakes
  * on a ring and reads the step's snapshot, so rings landing while it renders
  * collapse into one pull, and a frame the dashboard reads none of, which is
  * most of a house's traffic, wakes nobody.
  */
private[runtime] case class LiveSlug(
    slug: String,
    renderer: SignallingRef[IO, RendererState],
    // The same cache across swaps, emptied by each ([[install]]).
    cache: RenderCache,
    doorbell: SignallingRef[IO, Long],
    // The number the serving renderer's marker was logged at
    // ([[SourceKey.Dashboard]]), beside that renderer: a page echoing an
    // older one was painted by another.
    marked: Ref[IO, Option[(Renderer.Stamp, Long)]],
    // The step's newest snapshot, set before it rings ([[Snapshots.stepFor]]).
    published: SignallingRef[IO, Option[Shared]]
) {

  /** Empties the cache after the swap, not before, or a pull that read the old
    * renderer just ahead of the set refills it. One already rendering can still
    * install afterwards; its entry holds its bytes, not the renderer
    * ([[Renderer.generation]]). Then rings, so an idle session steps and meets
    * the swap ([[SessionSteps.swapAnswer]]).
    */
  def install(state: RendererState): IO[Unit] =
    renderer.set(state) *> cache.clear *> doorbell.update(_ + 1)
}

/** The dashboards one page shows, outermost first: the site's frame, then the
  * dashboard in it. A [[PagePart]] each, at its place here.
  */
private[runtime] final case class LivePage(parts: NonEmptyList[LiveSlug]) {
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
      RenderCache.create,
      SignallingRef[IO].of(0L),
      Ref[IO].of(Option.empty[(Renderer.Stamp, Long)]),
      SignallingRef[IO].of(Option.empty[Shared])
    ).mapN(LiveSlug(slug, renderer, _, _, _, _))
}

/** The live counterpart of the entrypoint's `dashboards` map (ADR 0021).
  * [[changes]] starts and stops the dashboard steps, so installing a slug is
  * starting its step. An evaluated site is diffed here ([[applySite]]), against
  * the content kept beside each slug, not by the caller.
  */
private[runtime] class LiveSite(
    entries: SignallingRef[IO, Map[String, Entry]],
    // May name a slug that no longer exists.
    preferred: Ref[IO, Option[String]],
    // For a dashboard pushed alone; `None` until an entrypoint has
    // evaluated.
    val defaults: Ref[IO, Option[Site.Defaults]],
    // Why the site on disk is not the one served ([[hold]]); `None` when it is.
    val held: SignallingRef[IO, Option[String]],
    // The slug the boot registered its `Failed` state under, so a workspace
    // that never evaluated shows the error at `/`, not a 404.
    fallback: String
) {

  def liveFor(slug: String): IO[Option[LiveSlug]] =
    entries.get.map(_.get(slug).map(_.live))

  /** What a page on `slug` is made of, `slug`'s own last. `None` for a slug no
    * path may name. The dashboard alone where it failed, or while no site has
    * evaluated, so there is no frame.
    */
  def pageOf(slug: String): IO[Option[LivePage]] =
    if (Dashboard.isFrameSlug(slug)) IO.none
    else
      entries.get.flatMap(es =>
        es.get(slug)
          .traverse(e =>
            e.live.renderer.get.map(st =>
              val frame = st.rendererOf
                .flatMap(r => es.get(r.validated.dashboard.frameSlug))
                .map(_.live)
              LivePage(NonEmptyList(e.live, Nil).prependList(frame.toList))
            )
          )
      )

  /** What anyone may do on one dashboard (issue #89), whose page has to admit
    * them whole: the frame's rule and its own. The frame is anybody's who may
    * open a dashboard in it, or a frame that asks nothing would let a stranger
    * press its buttons in a house with no public dashboard. `None` means `/`,
    * so `/` is gated by whatever it serves. Uncached, so a reload's access
    * change applies on the next request.
    */
  def permissionFor(slug: Option[String]): IO[Permission] =
    slug
      .fold(defaultSlug)(IO.pure)
      .flatMap(liveFor)
      .flatMap {
        case None       => IO.pure(Permission.none)
        case Some(live) =>
          live.renderer.get.flatMap {
            case RendererState.Ready(r) =>
              admission(live.slug, r).map(Permission(_, r.callOf))
            // Its page carries build diagnostics.
            case RendererState.Failed(_) => IO.pure(Permission.none)
          }
      }

  private def admission(slug: String, r: Renderer): IO[Admission] =
    serving.map { all =>
      val shown =
        if (Dashboard.isFrameSlug(slug))
          all.values
            .filter(v => !v.dashboard.isFrame && v.dashboard.frameSlug == slug)
        else List(r.validated)
      Admission(
        shown.toList.map(v =>
          all.get(v.dashboard.frameSlug).map(_.access).toList :+ v.access
        )
      )
    }

  def rendererFor(slug: String): IO[Option[Renderer]] =
    liveFor(slug).flatMap(
      _.traverse(_.renderer.get).map(_.flatMap(_.rendererOf))
    )

  /** [[PageWire.NavSignal]] for a page painted by `r`. */
  def navOf(r: Renderer): IO[Json] =
    navigable(r.reloadHash)
      .map(paths => Json.fromValues(paths.map(Json.fromString)))

  /** The dashboards, without the frames they are shown in. */
  def names: IO[List[String]] =
    entries.get.map(
      _.keys.toList.filterNot(Dashboard.isFrameSlug).sorted
    )

  /** What each slug serves now, frames included, so a reload validates only
    * what changed.
    */
  def serving: IO[Map[String, Dashboard.Validated]] =
    entries.get.flatMap(
      _.toList
        .traverse((slug, e) =>
          e.live.renderer.get.map(_.rendererOf.map(slug -> _.validated))
        )
        .map(_.flatten.toMap)
    )

  def live: IO[Map[String, LiveSlug]] =
    entries.get.map(_.view.mapValues(_.live).toMap)

  def changes: Stream[IO, Map[String, LiveSlug]] =
    entries.discrete.map(_.view.mapValues(_.live).toMap)

  /** The entity set the upstream subscription is narrowed to ([[HaFeed]]). Live
    * at both levels: the slug set, and each slug's renderer. Empty means
    * nothing is owed, not "unfiltered" (that is `None` one layer up).
    */
  def watchedEntities: Stream[IO, Set[String]] =
    changes.switchMap { slugs =>
      NonEmptyList.fromList(slugs.values.toList) match {
        case None       => Stream.emit(Set.empty[String])
        case Some(live) =>
          live
            .traverse(l =>
              l.renderer.map(
                _.rendererOf.fold(Set.empty[String])(_.watchedEntities)
              )
            )
            .discrete
            .map(_.reduceLeft(_ ++ _))
      }
    }.changes

  /** A slug the entrypoint owns keeps its origin, so the next reload restores
    * it; a new one is [[Origin.Pushed]], out of [[applySite]]'s reach.
    */
  def installPushed(slug: String, state: RendererState): IO[Unit] =
    LiveSlug.of(slug, state).flatMap { fresh =>
      entries
        .modify { es =>
          es.get(slug) match {
            case Some(existing) => (es, Some(existing.live))
            case None => (es + (slug -> Entry(fresh, Origin.Pushed)), None)
          }
        }
        .flatMap(_.traverse_(_.install(state)))
    }

  def setPreferred(slug: Option[String]): IO[Unit] = preferred.set(slug)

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
      prefer: Option[String]
  ): IO[Option[List[Change]]] =
    entries.get.flatMap { current =>
      val broken = dashboards.collect { case (slug, Left(why)) =>
        s"dashboard '$slug': $why"
      }
      if (broken.nonEmpty && current.values.exists(_.compiled))
        hold(broken.mkString("\n")).as(None)
      else
        held.set(None) *> setPreferred(prefer) *>
          install(current, planSite(current, dashboards)).map(Some(_))
    }

  private def install(
      current: Map[String, Entry],
      plan: SitePlan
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
      _ <- entries.update { es =>
        installs.foldLeft(es -- plan.removals) { case (acc, (slug, e, _, _)) =>
          // A slug a concurrent push added keeps its live slug, rather than
          // having a fresh one swapped in under open connections.
          acc + (slug -> acc.get(slug).fold(e)(o => e.copy(live = o.live)))
        }
      }
      _ <- installs.traverse_ { case (_, entry, state, _) =>
        entry.live.install(state)
      }
    } yield installs.map {
      case (slug, _, _, _) if Dashboard.isFrameSlug(slug) =>
        Change.Rebuilt(slug)
      case (_, _, _, change) => change
    } ++ plan.removals.toList
      .filterNot(Dashboard.isFrameSlug)
      .sorted
      .map(Change.Removed(_))

  /** The site on disk does not compile: what is served stays, membership and
    * settings included. A dashboard a broken boot left without a version shows
    * `message` instead of the one before it.
    */
  def hold(message: String): IO[Unit] =
    for {
      _ <- held.set(Some(message))
      current <- entries.get
      stale = current.collect {
        case (slug, Entry(live, Origin.FromSite(Left(was))))
            if was != message =>
          slug -> live
      }
      _ <- entries.update(es =>
        es ++ stale.keys.flatMap(slug =>
          es.get(slug)
            .map(e => slug -> e.copy(origin = Origin.FromSite(Left(message))))
        )
      )
      _ <- stale.values.toList
        .traverse_(_.install(RendererState.Failed(message)))
    } yield ()

  def defaultSlug: IO[String] =
    (preferred.get, names).mapN(defaultSlugFor).map(_.getOrElse(fallback))

  /** The dashboards whose head's unpatchable part is `head`, by path:
    * `d/<slug>`, and `` for the default.
    */
  def navigable(head: String): IO[List[String]] =
    (entries.get, defaultSlug).flatMapN { (es, home) =>
      es.toList
        .filterNot((slug, _) => Dashboard.isFrameSlug(slug))
        .flatTraverse((slug, e) =>
          e.live.renderer.get.map(
            _.rendererOf
              .filter(_.reloadHash == head)
              .toList
              .flatMap(_ => s"d/$slug" :: (if (slug == home) List("") else Nil))
          )
        )
        .map(_.sorted)
    }
}

private[runtime] object LiveSite {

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
    val installs = dashboards.sortBy(_._1).flatMap { case (slug, result) =>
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

  /** Membership only, never build status: a preferred dashboard that failed
    * shows its error page rather than bouncing `/` elsewhere.
    */
  def defaultSlugFor(
      preferred: Option[String],
      slugs: List[String]
  ): Option[String] =
    preferred
      .filter(slugs.contains)
      .orElse(Option.when(slugs.contains(DefaultSlug))(DefaultSlug))
      .orElse(slugs.sorted.headOption)

  /** Also the slug a boot with nothing to serve registers its failure under. */
  val DefaultSlug: String = "dashboard"

  def notServed(slug: String): FHError =
    FHError.notFound(s"no dashboard '$slug' is being served")

  def of(
      renderers: Map[String, SignallingRef[IO, RendererState]],
      content: Map[String, Either[String, Content]],
      defaultSlug: String,
      defaults: Option[Site.Defaults]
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
      entries <- SignallingRef[IO].of(seeded)
      preferred <- Ref[IO].of(Option(defaultSlug).filter(_.nonEmpty))
      siteDefaults <- Ref[IO].of(defaults)
      held <- SignallingRef[IO].of(Option.empty[String])
    } yield new LiveSite(entries, preferred, siteDefaults, held, defaultSlug)
}
