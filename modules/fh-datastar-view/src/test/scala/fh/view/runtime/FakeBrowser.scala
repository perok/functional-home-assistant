package fh.view.runtime

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.model.{Ix, TreeIndex}
import fh.view.testkit.FakePage
import org.http4s.{Method, Request, ServerSentEvent, Uri}

import scala.concurrent.duration.*

/** One viewer of a [[TestServer]] for the model-based oracle: a [[FakePage]]
  * fed what the real server sends it.
  *
  * A stream is the route's: [[connect]] opens it with what the page's
  * `data-init` carries, applies the opening block up to its cursor (or a
  * reload) and lets go, so the session lingers. While [[up]], the connection
  * loop is played by hand through an outlet of the browser's own: [[deliver]]
  * pulls at the doorbell and applies every frame the session's steps queued
  * (pulls, choices, popups) in the order they ran, as an attached stream would.
  * While down the session has no outlet and sends nothing; [[lose]] is a stream
  * breaking with frames still in flight. A press is a click: the page's handler
  * posts, and the answer goes back to the page that asked.
  *
  * Every IO here reads the page when it RUNS (`IO.defer`): built ahead of the
  * step before it (`action *> b.listsAsFresh`), one that read `current.query`
  * at construction loaded the fresh page at the query from before the press.
  */
final class FakeBrowser private (
    ts: TestServer,
    js: FakePage.Loader,
    private var current: FakePage
) {

  /** The outlet standing in for the stream while [[up]]. */
  private var outlet: Option[Outlet] = None

  /** What the last stream opened with, up to its cursor. */
  var lastOpening: Vector[ServerSentEvent] = Vector.empty

  def page: FakePage = current

  def up: Boolean = outlet.isDefined

  def conn: String = current.conn

  /** The stream from the page's own request; a `_reload` it sets loads the page
    * again at its URL and connects that one. The opening ends with the frame
    * carrying the hashes, which no live batch does.
    */
  def connect: IO[Unit] = IO.defer {
    val request = Request[IO](
      Method.GET,
      Uri.unsafeFromString(current.streamRequest)
    )
    val afterLoss = missed
    missed = false
    IO(current.reloadAsked).ifM(
      reload,
      IO { lastOpening = Vector.empty } *> opened(request) *>
        IO.whenA(afterLoss)(repeatOpening)
    )
  }

  /** A send that may repeat, the resume after a lost one (ADR 0011, statement
    * 4), applied a second time: it must place no member, and end as applied
    * once, which [[check]] compares with a fresh page.
    */
  private def repeatOpening: IO[Unit] = IO {
    lastOpening
      .filter(e =>
        e.eventType.contains("datastar-patch-elements") &&
          e.data.exists(
            _.linesIterator
              .exists(l => l == "mode before" || l == "mode append")
          )
      )
      .foreach(e => placedAfterLoss += e.data.getOrElse(""))
    if (!current.reloadAsked)
      lastOpening.foreach(e =>
        current(e.eventType.getOrElse(""), e.data.getOrElse(""))
      )
  }

  private val placedAfterLoss = List.newBuilder[String]

  private def opened(request: Request[IO]): IO[Unit] =
    ts.gatedApp
      .run(request)
      .flatMap(
        _.body
          .through(ServerSentEvent.decoder[IO])
          .evalTap(e =>
            IO {
              lastOpening = lastOpening :+ e
              current(e.eventType.getOrElse(""), e.data.getOrElse(""))
            }
          )
          .takeThrough(e =>
            !e.data.exists(d =>
              d.contains(Server.HeadHashSignal) ||
                d.contains(Server.ReloadSignal)
            )
          )
          .compile
          .drain
      )
      .timeout(15.seconds) *>
      session.flatMap(
        _.traverse_(s =>
          Outlet.create.flatMap(o => s.attach(o) *> IO { outlet = Some(o) })
        )
      ) *>
      IO(current.reloadAsked).ifM(reload, IO.unit)

  private def session: IO[Option[Session]] = IO.defer(ts.sessions.get(conn))

  private def reload: IO[Unit] = IO.defer {
    val query = current.query
    ts.page(query)
      .flatMap(html =>
        IO {
          current.close()
          current = FakeBrowser.load(ts, js, html, query)
        }
      ) *> connect
  }

  /** The stream dropped; the session lingers until something forgets it. What
    * it had not yet delivered is lost with it.
    */
  def drop: IO[Unit] = IO.defer {
    val gone = outlet
    outlet = None
    gone.traverse_(o => session.flatMap(_.traverse_(_.detach(o))))
  }

  /** What the connection loop would have sent by now. */
  def deliver: IO[Unit] = inFlight.flatMap { fs =>
    cutAt match
      case Some(applied) if fs.nonEmpty =>
        IO {
          cutAt = None
          missed = fs
            .drop(applied)
            .exists(_.data.exists(_.contains(s"\"${Server.CursorSignal}\"")))
          fs.take(applied).foreach(current(_))
        } *> drop
      case _ => IO(fs.foreach(current(_)))
  }

  private var cutAt: Option[Int] = None

  // The last cut kept a number from the page: a send was lost. Frames with
  // none (a choice's commit) are restated by the next opening instead.
  private var missed = false

  /** The stream breaks under the next delivery that carries anything: the page
    * applies only its first `applied` frames, the server believes it sent them
    * all.
    */
  def breakNext(applied: Int): IO[Unit] = IO { cutAt = Some(applied) }

  private def inFlight: IO[Vector[SseFrame]] = IO.defer {
    outlet.fold(IO.pure(Vector.empty[SseFrame])) { o =>
      session.flatMap(_.traverse_ { s =>
        ts.server
          .liveSlug(ts.slug)
          .flatMap(live => ts.server.pull(live, s))
      }) *> o.takeAll
    }
  }

  /** A click on what posts to `path`: the page's handler sends what it sends,
    * and the answer is the page's to apply.
    */
  def post(path: String): IO[Unit] =
    IO(current.press(path)) *> answerRequests

  /** Back, within the dashboard's own entries: the page posts its query. */
  def back: IO[Unit] = IO(current.back()).ifM(answerRequests, IO.unit)

  private def answerRequests: IO[Unit] = IO.defer {
    current.requests match
      case Nil => IO(current.reloadAsked).ifM(reload, IO.unit)
      case rs  =>
        rs.traverse_ { r =>
          IO.raiseUnless(r.method == "POST")(
            IllegalStateException(s"the page made a ${r.method} ${r.path}")
          ) *>
            ts.postAnswer(r.path, body = r.body)
              .flatMap((status, mediaType, body) =>
                IO(current.answer(r.id, status.code, mediaType, body))
              )
        } *> answerRequests
  }

  def choose(key: VarKey, value: Option[String]): IO[Unit] =
    ts.choice(key, value).flatMap(post)

  /** The page a refresh would show now, through a viewer that leaves at once so
    * it holds no floor for later steps.
    */
  def fresh: Resource[IO, FakePage] =
    Resource.fromAutoCloseable(IO.defer {
      val query = current.query
      ts.viewer(query)
        .flatTap(_.leave)
        .map(v => FakeBrowser.load(ts, js, v.document.html, query))
    })

  /** The oracle's check: once delivered, this page equals a fresh one, and each
    * host list its session holds is on the page and is the fresh page's own.
    */
  def check: IO[hedgehog.Result] =
    (
      fresh.use(f => IO(FakePage.matches(current, f))),
      listsInPage,
      listsAsFresh
    ).mapN((same, inPage, asFresh) =>
      same
        .and(inPage)
        .and(asFresh)
        .and(
          hedgehog.Result
            .assert(placedAfterLoss.result().isEmpty)
            .log(s"placed after a lost send: ${placedAfterLoss.result()}")
        )
        .log(s"conn $conn at ${current.query}")
    )

  /** The page this browser shows goes with it. */
  def close: IO[Unit] = IO(current.close())

  /** Each host this session holds a list for has the list a fresh load's
    * session holds, compared as [[Ix]] so a case's or clause's identity counts,
    * which the page's ids cannot show. A host it holds none for is allowed: a
    * forgotten page.
    */
  def listsAsFresh: IO[hedgehog.Result] = IO.defer {
    for {
      v <- ts.viewer(current.query)
      expected <- FakeBrowser.lists(v.session)
      _ <- v.leave
      held <- ts.sessions.get(conn).flatMap(_.traverse(FakeBrowser.lists))
    } yield {
      val wrong = held.toList.flatMap(_.toList).collect {
        case (host, shown) if !expected.get(host).contains(shown) =>
          s"$host: held $shown, fresh ${expected.get(host)}"
      }
      hedgehog.Result
        .assert(wrong.isEmpty)
        .log(
          wrong.mkString("host lists differ from a fresh load's:\n", "\n", "")
        )
    }
  }

  private def index: IO[TreeIndex] =
    ts.server
      .liveSlug(ts.slug)
      .flatMap(_.renderer.get)
      .map(_.rendererOf.fold(sys.error("no renderer"))(_.index))

  /** After a settle, each list this session holds is its host's children on the
    * page, in order.
    */
  def listsInPage: IO[hedgehog.Result] = IO.defer {
    (
      index,
      ts.sessions.get(conn).flatMap(_.traverse(FakeBrowser.lists))
    ).mapN { (index, held) =>
      val wrong = held.toList.flatMap(_.toList).collect {
        case (host, shown @ (first :: _))
            if current.siblingIds(index.id(first)) !=
              Some(shown.map(index.id)) =>
          s"${index.id(host)}: held ${shown.map(index.id)}, page ${current
              .siblingIds(index.id(first))}"
      }
      hedgehog.Result
        .assert(wrong.isEmpty)
        .log(wrong.mkString("host lists off the page:\n", "\n", ""))
    }
  }

  /** Everything this session holds below a host with a list is below one of its
    * keys, some clause of it: what lets a fill drop only those
    * ([[Patches.applied]]).
    */
  def heldUnderLists: IO[hedgehog.Result] = IO.defer {
    (index, ts.sessions.get(conn).flatMap(_.traverse(_.state.map(_.holds))))
      .mapN { (index, held) =>
        val holds = held.getOrElse(Map.empty)
        val wrong = holds.toList.flatMap { (host, h) =>
          h.shows.toList.flatMap { listed =>
            val under = listed.toList.flatMap(k => index.ixsOf(index.id(k)))
            holds.keysIterator
              .filter(ix =>
                ix != host && index.contains(host, ix) &&
                  !under.exists(index.contains(_, ix))
              )
              .map(ix => s"${index.id(ix)} under ${index.id(host)}")
          }
        }
        hedgehog.Result
          .assert(wrong.isEmpty)
          .log(wrong.mkString("held under no listed key:\n", "\n", ""))
      }
  }
}

object FakeBrowser {

  /** A page load, then its stream, as a browser opening `query`. */
  def open(
      ts: TestServer,
      js: FakePage.Loader,
      query: String = ""
  ): Resource[IO, FakeBrowser] =
    Resource
      .make(
        ts.page(query)
          .map(html => new FakeBrowser(ts, js, load(ts, js, html, query)))
      )(_.close)
      .evalTap(_.connect)

  private def load(
      ts: TestServer,
      js: FakePage.Loader,
      html: String,
      query: String
  ): FakePage =
    js.load(html, s"http://fake.test/d/${ts.slug}$query")

  private def lists(s: Session): IO[Map[Ix, List[Ix]]] =
    s.state.map(_.holds.flatMap((ix, h) => h.shows.map(l => ix -> l.toList)))

  /** Every session reaped, every stream cut. */
  def forgetAll(ts: TestServer, browsers: List[FakeBrowser]): IO[Unit] =
    ts.forgetConnections *> browsers.traverse_(_.drop)
}
