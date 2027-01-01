package fh.view.runtime.editor

import cats.effect.kernel.Ref
import cats.effect.std.{Mutex, Supervisor}
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.fetch.Answer
import fh.view.build.{
  BuildError,
  CardCatalogue,
  CardPlaces,
  DashboardBuild,
  Minifier,
  PklBuild,
  PklDraft,
  PlacedIslands,
  Site
}
import fh.view.model.{Dashboard, NodeId, PagePath, SitePaths}
import fh.view.runtime.ServerApp
import fh.view.runtime.session.LiveSite
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import io.circe.Json
import io.circe.syntax.*
import org.typelevel.log4cats.SelfAwareStructuredLogger
import org.typelevel.log4cats.noop.NoOpLogger

import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*

import Draft.*

/** What the site would be with one author's unsaved text, for their preview: a
  * site of its own, of the islands the pages open on it show. Each is the
  * served one, unless a file it is made from differs from what that was built
  * from; then it is built again, here alone. So nothing of it can reach
  * another's page, a save shows what is there already, and undoing everything
  * is the served site again.
  */
private[runtime] final class Draft private (
    val id: String,
    workspace: os.Path,
    live: LiveSite,
    private[runtime] val shown: LiveSite,
    pkl: PklDraft,
    minifier: Minifier,
    asked: SignallingRef[IO, Asked],
    // What the served site was built from.
    base: Ref[IO, Base],
    built: Ref[IO, Built],
    ended: SignallingRef[IO, Ended],
    installing: Mutex[IO],
    // A step's files stand until the next.
    evaluating: Mutex[IO],
    looked: Ref[IO, Option[CardCatalogue.Kept]],
    looks: SignallingRef[IO, Looks],
    beside: Supervisor[IO],
    // What the preview had with the texts built before the last.
    before: Ref[IO, SortedMap[Long, LiveSite.PlaceOf]],
    log: SelfAwareStructuredLogger[IO]
) {

  /** Why the text does not build; the preview then shows the last that did. */
  def problem: Stream[IO, Option[BuildError]] =
    ended.discrete.map(_.why)

  /** Its number, which [[build]] says once that has been built. */
  def write(unsaved: PklDraft.Sources): IO[Long] =
    asked
      .updateAndGet(a => a.copy(unsaved = unsaved, writing = a.writing + 1))
      .map(_.writing)

  /** The number of the text built last, why the site and that text are not, and
    * how often the cards were looked up.
    */
  private[editor] def build: Resource[IO, Signal[IO, Answer]] =
    live.problem
      .map(_.map(BuildError.of(_, workspace)))
      .hold1Resource
      .flatMap(site =>
        (site, ended: Signal[IO, Ended], looks: Signal[IO, Looks])
          .mapN((site, last, cards) =>
            Json.obj(
              "site" -> site.asJson,
              "built" -> last.writing.asJson,
              "text" -> last.why.asJson,
              "cards" -> Json.obj(
                "looks" -> cards.number.asJson,
                "why" -> cards.why.asJson
              )
            )
          )
          .discrete
          .changes
          .zipWithIndex
          .map((told, n) => Answer(n, told))
          .hold1Resource
      )

  /** What can be added ([[CardCatalogue]]): what was looked up last, whether
    * that still holds, and the number of that look. Where it does not hold it
    * is looked up again, and [[build]] says when that has ended.
    */
  def cards: IO[Json] =
    for {
      sources <- asked.get.flatMap(a => sourcesWith(a.unsaved))
      key <- blocking(CardCatalogue.key(workspace, sources))
      count <- looks.get
      last <- looked.get
      holds = last.exists(_.key == key)
      _ <- IO.unlessA(holds)(beside.supervise(look(key, sources)).void)
    } yield Json.obj(
      "catalogue" -> last.map(_.catalogue).asJson,
      "holds" -> holds.asJson,
      "looks" -> count.number.asJson
    )

  private def look(key: String, sources: PklDraft.Sources): IO[Unit] =
    // Asked for twice, the second has it from the first.
    evaluating.lock
      .surround(
        looked.get.flatMap(l =>
          IO.unlessA(l.exists(_.key == key))(lookUp(key, sources).void)
        )
      )
      .attempt
      .flatMap(r =>
        looks
          .update(l => Looks(l.number + 1, r.left.toOption.map(Site.messageOf)))
      )

  private def lookUp(
      key: String,
      sources: PklDraft.Sources
  ): IO[CardCatalogue.Kept] =
    for {
      all <- blocking(CardCatalogue.of(pkl, sources))
        // As if written anew, for `run` to let go of the evaluator in time.
        .guarantee(asked.update(identity))
        .flatMap(_.leftMap(FHError.badCondition).liftTo[IO])
      kept = CardCatalogue.Kept(key, all)
      _ <- looked.set(Some(kept))
      // One author's unsaved functions are not offered to the next.
      _ <- blocking {
        val saved = PklDraft.sourcesOf(workspace)
        if (CardCatalogue.key(workspace, saved) == key)
          CardCatalogue.write(workspace, kept)
      }
    } yield kept

  private def sourcesWith(unsaved: PklDraft.Sources): IO[PklDraft.Sources] =
    blocking(
      PklDraft.sourcesOf(workspace) ++
        unsaved.view.filterKeys(_.endsWith(".pkl"))
    )

  /** Where the card is written that the preview had under this id when `built`
    * was the text built last. An id is by place, so by now it can be another
    * card's; none where that is too long ago.
    */
  def placeOf(
      slug: String,
      card: NodeId,
      built: Long
  ): IO[Option[(NodeId, CardPlaces.Place)]] =
    // In this order: a later text has the earlier's places kept before it is
    // shown, so with none kept since, what was read is of `built`.
    (ended.get, shown.placeOf(slug, card), before.get).mapN(
      (last, now, earlier) =>
        earlier.get(built) match {
          case Some(places) => places(slug, card)
          case None         =>
            now.filter(_ =>
              last.writing == built && earlier.lastOption.forall(_._1 < built)
            )
        }
    )

  /** The page at `path`, from here on, and those of `others`, which are open
    * already; at once, as far as it is built.
    */
  def show(path: PagePath, others: Set[PagePath] = Set.empty): IO[Unit] =
    asked.update(_.copy(pages = others + path)) *> install

  /** Always for the pages asked for last, whichever a build was for: what
    * another put here would take their islands from under them.
    */
  private def install: IO[Unit] =
    installing.lock.surround(
      (live.taken, built.get.map(_.now), asked.get.map(_.pages)).flatMapN {
        (served, now, pages) =>
          val all = now.over(served)
          val theirs = islandsOf(all.paths, pages)
          IO.whenA(theirs.nonEmpty)(
            shown
              .take(
                all.copy(islands = all.islands.view.filterKeys(theirs).toMap)
              )
              .void
          )
      }
    )

  /** Builds what was asked for last, one at a time: what is asked meanwhile
    * waits, and only the newest of it is built.
    */
  private def run: Stream[IO, Nothing] =
    asked.discrete
      .evalMap(ask =>
        for {
          // Kept first: the step has the preview show the next text a moment
          // before that is the one built last.
          places <- shown.placesNow
          was <- ended.get
          // Another page of the same text leaves the cards where they are.
          _ <- IO.unlessA(was.writing == ask.writing)(
            before.update(b =>
              (b + (was.writing -> places)).takeRight(KeptPlaces)
            )
          )
          why <- told(step(ask))
          _ <- ended.set(Ended(ask.writing, why))
        } yield ()
      )
      .switchMap(_ =>
        Stream.sleep_[IO](Idle) ++ Stream.exec(blocking(pkl.rest()))
      )
      .concurrently(
        live.moves
          .debounce(Settled)
          // It starts with what is served, which moved only if it differs.
          .evalMap(_ =>
            (baseOf(workspace, live), base.get).flatMapN((now, was) =>
              IO.unlessA(now.served == was.served)(
                base.set(now) *>
                  asked.update(a => a.copy(moves = a.moves + 1))
              )
            )
          )
      )
      .drain

  /** A file can go while it is read; the next step reads it again. */
  private def told(step: IO[Option[BuildError]]): IO[Option[BuildError]] =
    step.handleErrorWith(
      log.warn(_)("unsaved text could not be drafted") *> lastWhy
    )

  private def lastWhy: IO[Option[BuildError]] = ended.get.map(_.why)

  /** Why it does not build. */
  private def step(ask: Asked): IO[Option[BuildError]] =
    for {
      from <- base.get
      sources <- sourcesWith(ask.unsaved)
      changed = (sources.keySet ++ from.sources.keySet)
        .filter(f => sources.get(f) != from.sources.get(f))
      wanted = Wanted(
        ask.pages,
        ask.moves,
        changed.map(f => f -> sources.get(f)).toMap
      )
      before <- built.get
      why <-
        if (before.wanted.contains(wanted)) lastWhy
        else
          (if (changed.isEmpty) IO.pure(Drafted.none)
           else
             evaluating.lock.surround(
               build(ask.pages, from, sources, changed)
             )).attempt
            .flatMap {
              case Right(now) => built.set(Built(Some(wanted), now)).as(None)
              case Left(e)    =>
                // What was built stands on; only what it was asked for is new.
                built
                  .update(_.copy(wanted = Some(wanted)))
                  .as(Some(BuildError.of(Site.messageOf(e), workspace)))
            }
            .flatTap(_ => install)
    } yield why

  /** The islands `pages` show that a changed file is read by, each from its own
    * file. The whole site where that would not do: an evaluation many times as
    * long (ADR 0037).
    */
  private def build(
      pages: Set[PagePath],
      from: Base,
      sources: PklDraft.Sources,
      changed: Set[String]
  ): IO[Drafted] =
    (live.taken, live.serving, blocking(from.imports)).flatMapN {
      (served, serving, imports) =>
        val files = served.islands.keySet
          .flatMap(slug =>
            CardPlaces.fileOf(served.places, slug).map(slug -> _)
          )
          .toMap
        val own = files.values.toSet
        def reads(file: String): Boolean =
          imports.forall(reached(file, _, own - file).exists(changed))
        val names = islandsOf(served.paths, pages).toList.sorted
        val stale = names.filter(files.get(_).exists(reads))
        // One with no file of its own is written in one of those.
        val whole = reads(Site.EntryFile) ||
          stale.exists(served.paths.holes.contains)
        val apart =
          if (whole) IO.pure(None)
          else alone(stale.map(n => n -> files(n)), served, serving, sources)
        apart.flatMap(_.fold(site(sources, serving))(IO.pure))
    }

  /** `None` where one of them has come to hold islands, which the site places.
    */
  private def alone(
      stale: List[(String, String)],
      served: LiveSite.Taken,
      serving: Map[String, Dashboard.Validated],
      sources: PklDraft.Sources
  ): IO[Option[Drafted]] =
    for {
      step <- evaluated(sources, stale.map(_._2).distinct, keep = true)
      defaults <- live.defaults.get
      now <- stale.foldM(serving) { case (around, (slug, file)) =>
        DashboardBuild
          .decode(
            step.rendered(file).value,
            defaults,
            step.files,
            Some(slug),
            minifier,
            around.values,
            d => {
              val named = Dashboard.withOwnIds(d)
              PlacedIslands(
                around.view.mapValues(v => Right(v.dashboard)).toMap
                  ++ Map(slug -> Right(named)),
                served.paths
              )(slug)
            },
            ServerApp.declared
          )
          .adaptError(e => failed(slug, Site.messageOf(e)))
          .map(around.updated(slug, _))
      }
      mine = stale.map(_._1).toSet
      places = stale.foldLeft(served.places) { case (all, (slug, file)) =>
        CardPlaces.without(all, slug) ++
          step
            .rendered(file)
            .places
            .map((at, place) =>
              CardPlaces.keyOf(slug, List(at)) -> place
            ) + (CardPlaces.keyOf(slug, Nil) -> CardPlaces.Place(file, 1, ""))
      }
      islands = now.view.filterKeys(mine).toMap
    } yield Option.unless(islands.values.exists(_.dashboard.holdsIslands))(
      Drafted(islands, None, Some(places))
    )

  private def site(
      sources: PklDraft.Sources,
      serving: Map[String, Dashboard.Validated]
  ): IO[Drafted] =
    for {
      step <- evaluated(sources, List(Site.EntryFile), keep = false)
      evaluated = step.rendered(Site.EntryFile)
      decoded <- Site.decode(
        evaluated.value,
        step.files,
        NoOpLogger[IO],
        minifier,
        serving,
        providers = ServerApp.declared
      )
      islands <- decoded.islands
        .traverse((slug, r) => r.leftMap(failed(slug, _)).map(slug -> _))
        .liftTo[IO]
    } yield Drafted(
      islands.toMap,
      Some(decoded.paths),
      Some(evaluated.places)
    )

  private def evaluated(
      sources: PklDraft.Sources,
      entries: List[String],
      keep: Boolean
  ): IO[PklDraft.Step] =
    blocking(pkl.eval(sources, entries, keep))
      .flatMap(_.leftMap(FHError.badCondition).liftTo[IO])
      .timed
      .flatMap((took, step) =>
        log
          .info(
            s"unsaved text: ${entries.mkString(", ")} evaluated in " +
              s"${took.toMillis} ms"
          )
          .as(step)
      )

  private def failed(slug: String, why: String): FHError =
    FHError.badCondition(s"${Dashboard.called(slug)}: $why")
}

private[runtime] object Draft {

  private val Idle: FiniteDuration = 2.minutes

  /** Builds a tap can be behind, while what is typed is sent bit by bit. */
  private val KeptPlaces = 3

  /** A reload installs its islands one by one. */
  private val Settled: FiniteDuration = 200.millis

  private def islandsOf(paths: SitePaths, pages: Set[PagePath]): Set[String] =
    pages.flatMap(paths.at(_).toList.flatMap(_.islands.toList))

  private def blocking[A](a: => A): IO[A] = IO.blocking(a)

  /** How often the cards were looked up, and why the last time gave none. */
  private final case class Looks(number: Long, why: Option[String])
      derives CanEqual

  /** `writing`: the newest that was built, or failed to; `why` it did. */
  private final case class Ended(writing: Long, why: Option[BuildError])
      derives CanEqual

  /** `writing` counts what the author sent, `moves` the served site's changes.
    */
  private final case class Asked(
      unsaved: PklDraft.Sources,
      writing: Long,
      pages: Set[PagePath],
      moves: Long
  ) derives CanEqual

  private final case class Wanted(
      pages: Set[PagePath],
      moves: Long,
      changed: Map[String, Option[String]]
  ) derives CanEqual

  /** What a build made: the islands that take the served ones' place, and,
    * where it was of the whole site, which stands in which.
    */
  private final case class Drafted(
      islands: Map[String, Dashboard.Validated],
      paths: Option[SitePaths],
      places: Option[CardPlaces.Places]
  ) {
    def over(served: LiveSite.Taken): LiveSite.Taken =
      LiveSite.Taken(
        served.islands ++ islands.view.mapValues(Right(_)),
        paths.getOrElse(served.paths),
        places.getOrElse(served.places),
        served.sources
      )
  }

  private object Drafted {
    val none: Drafted = Drafted(Map.empty, None, None)
  }

  private final case class Built(wanted: Option[Wanted], now: Drafted)

  /** The modules the served site was evaluated from, and which reads which. A
    * file saved since is not among them until its reload is done: the disk's
    * would have the served text pass for the saved one.
    */
  private final class Base(
      val served: LiveSite.Taken,
      workspace: os.Path
  ) {

    def sources: PklDraft.Sources = served.sources

    /** Asked of the disk, so of a file saved since as it is now: that one is
      * among the changed, whatever it reads.
      */
    lazy val imports: Option[Map[String, Set[String]]] =
      PklBuild
        .importsByFile(workspace, Site.EntryFile)
        .map(_.map((file, read) => nameOf(file) -> read.map(nameOf)))

    private def nameOf(p: os.Path): String = p.relativeTo(workspace).toString
  }

  private def baseOf(workspace: os.Path, live: LiveSite): IO[Base] =
    live.taken.map(Base(_, workspace))

  /** `from` and what it imports, not going on past `stops`. */
  private def reached(
      from: String,
      imports: Map[String, Set[String]],
      stops: Set[String]
  ): Set[String] = {
    @annotation.tailrec
    def go(left: List[String], seen: Set[String]): Set[String] = left match {
      case Nil                              => seen
      case f :: rest if seen(f) || stops(f) => go(rest, seen)
      case f :: rest                        =>
        go(imports.getOrElse(f, Set.empty).toList ++ rest, seen + f)
    }
    go(List(from), Set.empty)
  }

  /** `reads`: the entities each open draft shows, which the feed has to bring.
    */
  def open(
      workspace: os.Path,
      live: LiveSite,
      reads: SignallingRef[IO, Map[String, Set[String]]],
      minifier: Minifier,
      log: SelfAwareStructuredLogger[IO]
  ): Resource[IO, Draft] =
    for {
      id <- IO.randomUUID.map(_.toString).toResource
      shown <- LiveSite
        .of(Map.empty, Map.empty, SitePaths.flat(None), None)
        .toResource
      pkl <- Resource.make(blocking(PklDraft(workspace)))(p =>
        blocking(p.close())
      )
      asked <- SignallingRef[IO]
        .of(Asked(Map.empty, 0L, Set(PagePath.default), 0L))
        .toResource
      base <- baseOf(workspace, live).flatMap(Ref[IO].of(_)).toResource
      built <- Ref[IO].of(Built(None, Drafted.none)).toResource
      ended <- SignallingRef[IO].of(Ended(0L, None)).toResource
      installing <- Mutex[IO].toResource
      evaluating <- Mutex[IO].toResource
      looked <- blocking(CardCatalogue.read(workspace))
        .flatMap(Ref[IO].of(_))
        .toResource
      looks <- SignallingRef[IO].of(Looks(0L, None)).toResource
      beside <- Supervisor[IO]
      before <- Ref[IO]
        .of(SortedMap.empty[Long, LiveSite.PlaceOf])
        .toResource
      draft = new Draft(
        id,
        workspace,
        live,
        shown,
        pkl,
        minifier,
        asked,
        base,
        built,
        ended,
        installing,
        evaluating,
        looked,
        looks,
        beside,
        before,
        log
      )
      _ <- Resource.onFinalize(reads.update(_ - id))
      _ <- shown.watchedEntities
        .evalMap(ids => reads.update(_.updated(id, ids)))
        .compile
        .drain
        .background
      _ <- draft.run.compile.drain.background
    } yield draft
}
