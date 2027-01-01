// In `fh.view.runtime` so it can reach the `private[runtime]` readiness seams
// (`StateStore.changeSubscribers`, `Server.connectedSessions`, `Sessions`).
package fh.view.runtime

import api.homeassistant.HomeAssistantApi
import cats.effect.std.{Queue, Supervisor}
import cats.effect.{IO, Ref, Resource}
import io.github.iltotore.iron.refineUnsafe
import cats.syntax.all.*
import com.comcast.ip4s.{Port, host, port}
import fh.view.runtime.decide.VarKey
import fh.view.runtime.homeassistant.{HaFeed, StateChange, StateStore}
import fh.view.runtime.editor.LanguageServer
import fh.view.runtime.http.{PageWire, Server}
import fh.view.runtime.render.{Renderer, SseFrame}
import fh.view.runtime.session.{
  LiveSite,
  Reached,
  RendererState,
  Session,
  Sessions,
  Tenure
}
import fh.view.auth.{AuthSessions, HaOAuth}
import fh.view.build.{Minifier, Site}
import fh.view.model.{Access, CallDecl, Dashboard, SitePaths, VarValue}
import fh.view.telemetry.{Logging, Meters, Telemetry}
import fh.view.testkit.{
  FakeConfig,
  FakeHomeAssistant,
  FixtureEntity,
  PklFixture,
  PklWorkspace,
  TestAuth
}
import fs2.concurrent.{Signal, SignallingRef}
import fs2.io.file.{Path, Watcher}
import org.http4s.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import org.http4s.jdkhttpclient.JdkHttpClient
import org.http4s.server.websocket.WebSocketBuilder2

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*

extension (store: StateStore) {

  /** Each change list after the seed, as a subscriber sees the store move. */
  def changes: fs2.Stream[IO, List[StateChange]] =
    store.frames.drop(1).map(_.changes)
}

/** [[ServerApp.assemble]] with only its edges stubbed: the HA socket is a
  * [[FakeHomeAssistant]] handed over as a connection only [[haDown]] closes,
  * HA's token endpoint and the asset CDN are in-process stubs, and the source
  * watcher is a [[TestServer.FakeWatcher]] fed by [[edit]]. Everything else —
  * the feed's reconnect and narrowing, the auth routes, the error boundary — is
  * the production wiring, and requests go through the app production binds.
  */
final class TestServer(
    val fake: FakeHomeAssistant,
    val store: StateStore,
    val server: Server,
    val slug: String,
    val auth: TestAuth,
    val sessions: Sessions,
    val site: LiveSite,
    app: HttpApp[IO],
    healthy: Signal[IO, Boolean],
    haUp: SignallingRef[IO, Boolean],
    watcher: TestServer.FakeWatcher,
    supervisor: Supervisor[IO],
    clients: Ref[IO, List[TestServer.LiveClient]],
    private[runtime] val link: Ref[IO, TestServer.Link]
) {

  /** The next page-stream event holding `marker`, and every event after it,
    * reach the browser `d` late, in order: a link stalling mid-opening. Only on
    * the port [[TestServer.servedWorkspace]] binds, as is
    * [[holdNavigateAnswers]].
    */
  def stallStreamAt(marker: String, d: FiniteDuration): IO[Unit] =
    link.update(_.copy(stallAt = Some(marker -> d)))

  /** Each navigate post is served, its opening sent, and its answer held `d`.
    * Held here, not in a Playwright route: a route's handler runs on the test's
    * own thread, so its wait stopped the test acting during it.
    */
  def holdNavigateAnswers(d: FiniteDuration): IO[Unit] =
    link.update(_.copy(navigateAnswer = d))

  /** HA's socket closes and every reconnect waits, so the feed's own health
    * falls, the one the banner and the page read.
    */
  def haDown: IO[Unit] =
    haUp.set(false) *> healthy.waitUntil(!_)

  /** An author saving `file`: written, then announced as the OS watcher would,
    * once the server watches it or its directory. Returns before the debounced
    * reload runs.
    */
  def edit(file: os.Path, content: String): IO[Unit] =
    watcher.edit(file, content)

  /** An edit of the inline CSS and scripts of the island `slug` alone. */
  def restyle(slug: String)(
      css: String => String,
      script: String => String = identity
  ): IO[Unit] =
    site
      .rendererFor(slug)
      .flatMap(_.liftTo[IO](RuntimeException(s"'$slug' is not served")))
      .flatMap(r =>
        site.installPushed(
          slug,
          RendererState.Ready(Renderer(r.validated.inline(css, script)))
        )
      )

  /** '''`n` counts the dashboard's step too.''' A test adding its own
    * subscriber must wait for two: waiting for one is answered by the step, and
    * an emit can land before the test's stream attaches, failing as a `take(1)`
    * timeout rather than a wrong value.
    */
  def awaitChangeSubscribers(n: Int): IO[Unit] =
    store.changeSubscribers.filter(_ >= n).head.compile.drain

  /** Await `n` adopted sessions (`Tenure.Held`). Nothing is pushed, so a test
    * waits for a connection that will pull.
    *
    * Necessary but not sufficient for a test expecting a change as a live
    * patch: a session is adopted before its opening block runs, so the change
    * can land in the opening repaint. Such a test uses [[connect]], which
    * returns after the opening block.
    */
  def awaitSharedSubscribers(n: Int = 1): IO[Unit] =
    server.connectedSessions.filter(_ >= n).head.compile.drain

  /** The smoke suites' one gate before `fake.emit`. `subscribers` defaults to
    * 1: the dashboard's step is the only consumer of `changes`, however many
    * connections are open.
    */
  def awaitLive(subscribers: Int = 1): IO[Unit] =
    awaitChangeSubscribers(subscribers) *> awaitSharedSubscribers(1)

  /** Await the stream of the page named `conn`: a navigate posted before it is
    * refused, and the page then loads its target instead.
    */
  def awaitPageStream(conn: String): IO[Unit] =
    TestServer.poll(sessions.streamOf(conn))(_.isDefined).void

  /** The state of an idle page once its stream has dropped and
    * [[Server.LingerWindow]] has passed. Reaping cuts the browser's stream, so
    * Datastar reconnects for real: the path ADR 0009's known gap hid three
    * times.
    */
  def forgetConnections: IO[Int] = server.forgetSessions

  /** How many fetches' answers the store holds for the steps. */
  def answersHeld: IO[Int] = store.current.map(_.answers.size)

  /** [[answersHeld]] at every version from here on. */
  def answersHeldEach: fs2.Stream[IO, Int] =
    store.frames.map(_.state.answers.size)

  /** After [[forgetConnections]]: the browser has noticed. */
  def awaitNoConnections: IO[Unit] =
    server.connectedSessions.filter(_ == 0).head.compile.drain

  /** `as` is the session id presented; `None` is an anonymous browser.
    * Defaulted to the harness admin.
    */
  def run(
      req: Request[IO],
      as: Option[String] = Some(auth.defaultSession)
  ): IO[Response[IO]] =
    app.run(as.fold(req)(id => req.addCookie(AuthSessions.CookieName, id)))

  /** With the harness admin's cookie on every request, for suites driving
    * routes directly; without it every gated route answers 303/401.
    */
  val gatedApp: HttpApp[IO] = HttpApp[IO](req => run(req))

  private def bodyOf(resp: Response[IO]): IO[String] =
    resp.body.through(fs2.text.utf8.decode).compile.string

  /** The bytes a browser gets before any script runs, where first-paint claims
    * have to be checked.
    */
  def page(
      query: String = "",
      as: Option[String] = Some(auth.defaultSession)
  ): IO[String] =
    pageResponse(query, as).flatMap(bodyOf)

  def pageResponse(
      query: String = "",
      as: Option[String] = Some(auth.defaultSession)
  ): IO[Response[IO]] =
    run(
      Request[IO](Method.GET, Uri.unsafeFromString(s"/d/$slug$query")),
      as
    )

  /** The call the page renders on `node`, as its browser posts it. */
  def pressOf(
      node: String,
      query: String = "",
      as: Option[String] = Some(auth.defaultSession)
  ): IO[String] =
    page(query, as).map(html =>
      TestServer
        .pressIn(html, node)
        .getOrElse(
          sys.error(s"no call on $node in the page: $html")
        )
    )

  /** The press of a call the page may not have opened (a popup's, a panel's):
    * the first whose declaration `p` holds for.
    */
  def pressWhere(p: CallDecl.Service => Boolean): IO[String] =
    presses.map(
      _.collectFirst { case (d, url) if p(d) => url }
        .getOrElse(sys.error("no such call on the dashboard"))
    )

  /** Every service call a node outside a set places, beside its press: the
    * first of one with steps.
    */
  def presses: IO[List[(CallDecl.Service, String)]] =
    server
      .liveSlug(slug)
      .flatMap(_.renderer.get)
      .map(
        _.rendererOf.toList
          .flatMap(_.presses(slug))
          .flatMap((d, url) =>
            d.each.collectFirst { case s: CallDecl.Service => s -> url }
          )
      )

  /** The press choosing `value` for `key` (`None` clears it), as a node placing
    * that choice posts it.
    */
  def choice(key: VarKey, value: Option[String]): IO[String] =
    (server.liveSlug(slug).flatMap(_.renderer.get), store.current).mapN {
      (state, now) =>
        state.rendererOf
          .flatMap(r =>
            r.choicePress(
              slug,
              key,
              value.map(_.refineUnsafe[VarValue.Token]),
              r.shared(now).viewing(r.vars.env(Map.empty))
            )
          )
          .getOrElse(sys.error(s"no node places the choice $value of $key"))
    }

  /** [[choice]] of `value`, posted under `conn`: the status and the body. */
  def choose(
      conn: String,
      key: VarKey,
      value: Option[String]
  ): IO[(Status, String)] =
    choice(key, value).flatMap(
      postResult(_, body = s"""{"${PageWire.ConnSignal}":"$conn"}""")
    )

  /** An action that works answers 204 and nothing else; the effect is the
    * recorded [[ServiceCall]].
    */
  def post(
      path: String,
      as: Option[String] = Some(auth.defaultSession),
      body: String = ""
  ): IO[Status] =
    postResult(path, as, body).map(_._1)

  /** A refused action answers 200 carrying the signals that report it (ADR
    * 0024), so a refusal is read from the body. `body` is the signals a
    * Datastar action sends.
    */
  def postResult(
      path: String,
      as: Option[String] = Some(auth.defaultSession),
      body: String = ""
  ): IO[(Status, String)] =
    postAnswer(path, as, body).map((status, _, text) => status -> text)

  /** [[postResult]] with the media type, which decides how Datastar reads the
    * body: a refusal's signals are JSON, not an event stream.
    */
  def postAnswer(
      path: String,
      as: Option[String] = Some(auth.defaultSession),
      body: String = "",
      headers: Headers = Headers.empty
  ): IO[(Status, String, String)] =
    run(
      Request[IO](
        Method.POST,
        Uri.unsafeFromString("/" + path.stripPrefix("/"))
      ).withEntity(body).putHeaders(headers),
      as
    ).flatMap(resp =>
      bodyOf(resp).map(
        (
          resp.status,
          resp.contentType.fold("")(t =>
            s"${t.mediaType.mainType}/${t.mediaType.subType}"
          ),
          _
        )
      )
    )

  /** A page load: the document and the stream URL its `data-init` would open,
    * with the `conn` it minted. Its session is [[Taps.attach]]ed, so what its
    * steps send can be read before any stream opens.
    */
  def load(query: String = ""): IO[TestServer.Document] =
    page(query).map(TestServer.Document.of).flatTap { doc =>
      sessions.get(doc.conn).flatMap(_.traverse_(Taps.attach))
    }

  def get(uri: Uri): IO[Response[IO]] = run(Request[IO](Method.GET, uri))

  private val patchUri: Uri =
    Uri.unsafeFromString(s"/sse/dashboard/$slug/patch")

  def sse(as: Option[String] = Some(auth.defaultSession)): IO[Response[IO]] =
    run(Request[IO](Method.GET, patchUri), as)

  /** A live connection collecting its events for [[TestServer.LiveClient]],
    * returned once its opening block is in. `query` carries what a document
    * would hand back, such as `?ui.<id>=<n>` (see [[PageWire.Restore]]).
    */
  def connect(query: String = ""): IO[TestServer.LiveClient] =
    for {
      seen <- Ref[IO].of(Vector.empty[ServerSentEvent])
      resp <- run(
        Request[IO](
          Method.GET,
          Uri.unsafeFromString(s"/sse/dashboard/$slug/patch$query")
        )
      )
      // Supervised: the body carries the connection's `keepAlive` stream, and
      // with no socket to close it a bare fiber outlives the test.
      _ <- supervisor.supervise(
        resp.body
          .through(ServerSentEvent.decoder[IO])
          .evalMap(e => seen.update(_ :+ e))
          .compile
          .drain
      )
      client = new TestServer.LiveClient(seen)
      // With no document the session starts told nothing, so the opening says
      // whether HA is down.
      _ <- fs2.Stream
        .repeatEval(seen.get <* IO.sleep(10.millis))
        .find(es =>
          es.exists(carries(PageWire.SendSignal)) &&
            es.exists(carries(PageWire.HaDownSignal))
        )
        .compile
        .drain
        .timeout(60.seconds)
      _ <- clients.update(_ :+ client)
    } yield client

  private def carries(signal: String)(e: ServerSentEvent): Boolean =
    e.eventType.contains("datastar-patch-signals") &&
      e.data.exists(_.contains(signal))

  /** One HA frame through the fake, returned once every [[connect]]ed client
    * has what it is owed. Two gates: [[served]] proves every session pulled
    * this version, then [[TestServer.LiveClient.arrived]] that the bytes
    * landed. A client owed nothing receives nothing, so "the frame is done" has
    * to be asked of the server.
    */
  def change(entityId: String, state: String): IO[Unit] =
    frame(FixtureEntity(entityId, state))

  def frame(entities: FixtureEntity*): IO[Unit] =
    record(entities*) *> served *> clients.get.flatMap(_.traverse_(_.arrived))

  /** Not `Sessions.floor`, which includes `Lingering` and `Fresh` sessions: one
    * with no stream never pulls, so waiting on it times out, and the test that
    * left it fails elsewhere, intermittently.
    *
    * A session is served when it pulled up to the store, or when nothing the
    * dashboard reads changed after its position: such a frame rings no one.
    */
  private def served: IO[Unit] =
    fs2.Stream
      .repeatEval(
        (store.current, sessions.forSlug(slug), renderer).flatMapN {
          (now, all, r) =>
            all
              .traverse(s =>
                (s.tenure.get, s.state.map(_.innermost.position)).tupled
              )
              .map(_.collect { case (_: Tenure.Held, at) => at })
              .map(live =>
                live.nonEmpty &&
                  live.forall(at =>
                    at >= now.version ||
                      !r.reads(now.log.since(at + 1).toList)
                  )
              )
        } <* IO.sleep(5.millis)
      )
      .find(identity)
      .compile
      .drain
      .timeout(60.seconds)

  /** What one client connected at `query` is sent for `frames`, as the data
    * lines a browser parses. The opening block is left out: a first paint can
    * already carry what the frames are meant to deliver.
    */
  def sentAfter(frames: IO[Unit], query: String = ""): IO[String] =
    for {
      client <- connect(query)
      _ <- client.drain
      _ <- frames
      sent <- client.drain
    } yield sent.flatMap(_.data).mkString("\n")

  /** From here on every card that reads an entity in state `at` raises. */
  def raiseAt(at: String): IO[Unit] =
    for {
      live <- server.liveSlug(slug)
      serving <- live.renderer.get
      _ <- serving.rendererOf.traverse_(r =>
        live.install(RendererState.Ready(RaisingRenderer(r.validated, at)))
      )
    } yield ()

  /** One HA frame through the fake, returned once the store holds it. Nothing
    * is pulled: that is [[TestServer.Viewer]]'s or a connection's.
    */
  def record(entities: FixtureEntity*): IO[Unit] =
    recorded(fake.emitFrame(entities.toList))

  /** [[record]] of `entityId` leaving HA. */
  def recordRemoval(entityId: String): IO[Unit] =
    recorded(fake.remove(entityId))

  /** `emit` must move the store, or this times out. Returned once the slug's
    * step has published it too: a pull reads the step's snapshot, not the
    * store.
    */
  private def recorded(emit: IO[Unit]): IO[Unit] =
    for {
      live <- server.liveSlug(slug)
      // A swap logs its marker, which moves the store too: one landing after
      // `before` was read passed for the emit.
      _ <- TestServer.poll((live.renderer.get, live.marked.get).tupled) {
        (installed, marked) =>
          installed.rendererOf.forall(r => marked.exists(_._1 eq r.generation))
      }
      // A topic delivers only to current subscribers, and the dashboard step
      // starts asynchronously, so a frame that beats it rings nobody.
      // Connecting a client does not imply it.
      _ <- awaitChangeSubscribers(1).timeout(60.seconds)
      before <- store.version
      _ <- emit
      now <- TestServer.poll(store.version)(_ > before)
      _ <- TestServer.poll(
        (live.renderer.get, live.published.get).mapN((installed, at) =>
          installed.rendererOf.isEmpty || at.exists(_.version >= now)
        )
      )(identity)
    } yield ()

  private def renderer: IO[Renderer] =
    server
      .liveSlug(slug)
      .flatMap(_.renderer.get)
      .flatMap(st =>
        IO.fromOption(st.rendererOf)(IllegalStateException(s"'$slug' failed"))
      )

  /** A page load whose stream never opens, pulled by hand: what the connection
    * loop sends one client, with the test choosing when it pulls. Several
    * [[record]]s before one [[TestServer.Viewer.pull]] are a slow client
    * catching up.
    */
  def viewer(query: String = ""): IO[TestServer.Viewer] =
    for {
      doc <- load(query)
      session <- sessions
        .get(doc.conn)
        .flatMap(IO.fromOption(_)(IllegalStateException("no document session")))
      cursor <- IO.fromOption(
        PageWire.cursorOf(Request[IO](Method.GET, doc.stream))
      )(IllegalStateException(s"no cursor on ${doc.stream}"))
    } yield new TestServer.Viewer(this, doc, session, cursor)

  /** A stream carrying `cursor`, from the page whose session is `conn`'s; with
    * none, from a browser this server holds no session for, which repaints. See
    * [[TestServer.reconnect]].
    */
  def reconnect(
      cursor: Option[PageWire.Cursor],
      conn: Option[String] = None
  ): IO[String] =
    TestServer.reconnect(gatedApp, slug, cursor, conn)
}

object TestServer {

  /** A frame's data without a choice's send number, which rides in the commit's
    * frame when the choice patched; `ReconnectSuite` is what checks it.
    */
  def unbatched(data: String): String = {
    val send =
      s""""${PageWire.CursorSignal}":\\{"p\\d":\\{"${PageWire.SendSignal}":\\d+,"${PageWire.OwnSignal}":\\d+\\}\\}"""
    data.replaceFirst(s",$send|$send,", "")
  }

  /** `tapMod.post`'s URL for `node` in `html`: what a press on it posts to. */
  def pressIn(html: String, node: String): Option[String] =
    s"""sse/call/[^/']+/[0-9a-f]{16}\\?node=${java.util.regex.Pattern.quote(
        node
      )}'""".r
      .findFirstIn(html)
      .map(_.stripSuffix("'"))

  final case class Document(html: String, stream: Uri, conn: String)

  object Document {
    def of(html: String): Document = {
      val stream = Uri.unsafeFromString(
        "/" + html
          .split(StreamUrlMarker)(1)
          .split("'")(0)
          // As a browser parses the attribute.
          .replace("&amp;", "&")
      )
      Document(html, stream, stream.query.params(PageWire.ConnSignal))
    }
  }

  /** Delivers an event only for what the server watches, as the OS does, so
    * [[TestServer.edit]] also proves the watch set covers the file.
    */
  final class FakeWatcher(
      queue: Queue[IO, Watcher.Event],
      watched: SignallingRef[IO, Set[Path]]
  ) extends ServerApp.SourceWatcher {

    def watch(path: Path): IO[IO[Unit]] =
      watched.update(_ + path).as(watched.update(_ - path))

    def events: fs2.Stream[IO, Watcher.Event] =
      fs2.Stream.fromQueueUnterminated(queue)

    def edit(file: os.Path, content: String): IO[Unit] = {
      val path = Path.fromNioPath(file.toNIO)
      val covered = (w: Set[Path]) =>
        w.contains(path) || path.parent.exists(w.contains)
      for {
        _ <- watched
          .waitUntil(covered)
          .timeout(60.seconds)
          .adaptError(_ => IllegalStateException(s"$file is not watched"))
        existed <- IO.blocking(os.exists(file))
        _ <- IO.blocking(os.write.over(file, content))
        _ <- queue.offer(
          if existed then Watcher.Event.Modified(path, 1)
          else Watcher.Event.Created(path, 1)
        )
      } yield ()
    }
  }

  private object FakeWatcher {
    def create: IO[FakeWatcher] =
      (
        Queue.unbounded[IO, Watcher.Event],
        SignallingRef[IO].of(Set.empty[Path])
      ).mapN(new FakeWatcher(_, _))
  }

  /** See [[TestServer.viewer]]. */
  final class Viewer(
      ts: TestServer,
      val document: Document,
      val session: Session,
      documentCursor: PageWire.Cursor
  ) {

    /** Encoded as the stream sends it; `Nil` when owed nothing. */
    def pull: IO[List[SseFrame]] = ts.server.pull(session)

    def step(entities: FixtureEntity*): IO[List[SseFrame]] =
      ts.record(entities*) *> pull

    /** What this client would echo on a reconnect. */
    def cursor: IO[PageWire.Cursor] =
      session.state.map(s =>
        documentCursor.copy(sends = s.parts.map(_.sent).toList)
      )

    /** The send the document rendered into itself. */
    def documentSend: Reached = documentCursor.sends.head

    /** This page reconnecting, having applied send `n` and nothing after. */
    def reconnectAt(n: Reached): IO[String] =
      ts.reconnect(
        Some(documentCursor.copy(sends = List(n))),
        Some(document.conn)
      )

    /** The page is gone: what the slug records next, nobody is watching. */
    def leave: IO[Unit] = ts.sessions.deregisterIf(document.conn, session)
  }

  /** Carrying `cursor` as a reconnect's signals do, read up to its cursor or
    * its reload.
    */
  def reconnect(
      app: HttpApp[IO],
      slug: String,
      cursor: Option[PageWire.Cursor],
      conn: Option[String] = None
  ): IO[String] = {
    val signals = cursor.toList.map(c =>
      s""""${PageWire.CursorSignal}":{""" +
        s""""${PageWire.ReloadHashSignal}":"${c.reloadHash}",""" +
        s""""${PageWire.PatchHashSignal}":"${c.patchHash}",""" +
        c.sends.zipWithIndex
          .map((send, place) =>
            s""""p$place":{"${PageWire.SendSignal}":${send.store},""" +
              s""""${PageWire.OwnSignal}":${send.own}}"""
          )
          .mkString(",") + "}"
    ) ++ conn.map(c => s""""${PageWire.ConnSignal}":"$c"""")
    val stream = Uri.unsafeFromString(s"/sse/dashboard/$slug/patch")
    val uri =
      if (signals.isEmpty) stream
      else stream.withQueryParam("datastar", signals.mkString("{", ",", "}"))
    app
      .run(Request[IO](Method.GET, uri))
      .flatMap(
        _.body
          .through(fs2.text.utf8.decode)
          .scan("")(_ + _)
          .takeThrough(seen =>
            !seen.contains(PageWire.ReloadHashSignal) &&
              !seen.contains(PageWire.ReloadSignal)
          )
          .compile
          .lastOrError
      )
      .timeout(60.seconds)
  }

  private[runtime] def poll[A](read: IO[A])(done: A => Boolean): IO[A] = {
    def loop: IO[A] =
      read.flatMap(a => if (done(a)) IO.pure(a) else IO.sleep(1.millis) *> loop)
    loop.timeout(60.seconds)
  }

  /** Returns once `count` has stood still for a while. */
  private[runtime] def quiet(count: IO[Int]): IO[Unit] =
    fs2.Stream
      .repeatEval(count <* IO.sleep(25.millis))
      .drop(6)
      // Four equal readings, not two: a batch's events can arrive more than a
      // sample apart under load, and two samples returned mid-batch in CI.
      .sliding(4)
      .find(w => w.toList.distinct.sizeIs == 1)
      .compile
      .drain

  private val StreamUrlMarker: String = """data-init="@get\('"""

  final class LiveClient(seen: Ref[IO, Vector[ServerSentEvent]]) {

    def drain: IO[List[ServerSentEvent]] =
      seen.getAndSet(Vector.empty).map(_.toList)

    /** Quiet alone cannot tell "nothing was produced" from "nothing has arrived
      * yet", so it follows [[TestServer.change]]'s server-side proof that every
      * session pulled the frame. A pull that owes a client nothing sends
      * nothing, not even a cursor, so waiting for one would hang on exactly the
      * clients this checks are left alone.
      */
    def arrived: IO[Unit] = quiet(seen.get.map(_.size))
  }

  /** A model dashboard as the site's starting content, so no Pkl is evaluated.
    */
  def resource(
      dashboard: Dashboard,
      entities: List[FixtureEntity],
      // What a CLI pull fetches over `/system/pkl/` (ADR 0010); an empty one
      // when not named.
      workspace: Option[os.Path] = None,
      // The site default the gate falls back to when the dashboard sets none.
      access: Access = Access.default,
      windows: Server.SessionWindows = Server.SessionWindows.default,
      config: FakeConfig = FakeConfig(),
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      otel: Telemetry.Otel = Telemetry.Otel.noop,
      // More dashboards on the same site, under their own slugs.
      others: List[Dashboard] = Nil,
      // The site's own island; without one a page is the dashboard alone, as it
      // is until a site has evaluated.
      root: Option[Dashboard] = None,
      // Where they stand; unsaid, all among the site's own.
      paths: Option[SitePaths] = None
  ): Resource[IO, TestServer] =
    for {
      validated <- (dashboard :: others)
        .traverse(d =>
          IO.fromEither(
            d.validated
              .leftMap(errs =>
                IllegalArgumentException(
                  s"'${d.slug}' does not validate: ${errs.mkString("; ")}"
                )
              )
          ).map(_.withAccess(access))
        )
        .flatMap(ds => root.traverse(rootFor(_, dashboard)).map(ds ++ _))
        .toResource
      fake <- FakeHomeAssistant.create(entities, config).toResource
      dir <- workspace.fold(tempDir("fh-workspace"))(Resource.pure)
      booted <- assemble(
        fake,
        dir,
        startingWith(validated, paths),
        windows = windows,
        historyClock = historyClock,
        otel = otel
      )
      ts <- inProcess(fake, dashboard.slug, booted)
    } yield ts

  /** [[resource]], but from a Pkl entry source through the real build path
    * (`ServerApp.prepareRenderers`): the Tier-A seam (ADR 0009) where authoring
    * and runtime meet with only the HA socket stubbed.
    *
    * The entry is its own module, named under `slug` by the one entrypoint (ADR
    * 0021). The dump and the fake are both made of `entities`, so the dashboard
    * is authored against, built from and rendered with one source of state;
    * they must cover every `dump.entities.<key>` it references.
    */
  def fromWorkspace(
      slug: String,
      entrySource: String,
      entities: List[FixtureEntity],
      config: FakeConfig = FakeConfig(),
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      settings: String = "",
      others: List[(String, String)] = Nil,
      windows: Server.SessionWindows = Server.SessionWindows.default
  ): Resource[IO, TestServer] =
    for {
      tmp <- stageWorkspace(slug, entrySource, entities, others, settings)
      fake <- FakeHomeAssistant.create(entities, config).toResource
      booted <- assemble(
        fake,
        tmp,
        ServerApp.prepareRenderers(_, tmp, None),
        historyClock = historyClock,
        windows = windows
      )
      ts <- inProcess(fake, slug, booted)
    } yield ts

  /** [[fromWorkspace]] on a real port with the theme's assets. The entry must
    * set `access = c.access.public`: a Playwright page cannot be handed a
    * cookie first.
    */
  def servedWorkspace(
      slug: String,
      entrySource: String,
      entities: List[FixtureEntity],
      config: FakeConfig = FakeConfig(),
      // More dashboards on the same site, by slug; the first is the default.
      others: List[(String, String)] = Nil,
      // What `site.pkl` sets beside its card, `c` and `dump` imported.
      settings: String = "",
      // The frame's `header` and `nav`.
      bars: String = "",
      // `/edit`'s language server ([[LspClient.pkls]]), a process per page.
      languageServer: Option[LanguageServer] = None
  ): Resource[IO, (TestServer, Uri)] =
    for {
      tmp <- stageWorkspace(slug, entrySource, entities, others, settings, bars)
      fake <- FakeHomeAssistant.create(entities, config).toResource
      // What a browser is shown is what production serves: minified.
      minifier <- Minifier.stored(minifiedStore).toResource
      booted <- assemble(
        fake,
        tmp,
        ServerApp.prepareRenderers(_, tmp, None, minifier = minifier),
        cdnClient,
        minifier = minifier,
        languageServer = languageServer
      )
      prepared = booted.assembled.prepared
      _ <- IO
        .fromOption(prepared.states.get(slug).flatMap(_.rendererOf))(
          RuntimeException(s"'$slug' did not build: ${prepared.states}")
        )
        .toResource
      bound <- bind(fake, slug, booted)
    } yield bound

  /** A workspace booted as it stands, whatever its `site.pkl` says, a broken
    * one included; the server's slug is the site's default.
    */
  def ofWorkspace(
      workspace: os.Path,
      entities: List[FixtureEntity] = Nil,
      config: FakeConfig = FakeConfig(),
      windows: Server.SessionWindows = Server.SessionWindows.default,
      refreshed: Boolean = false
  ): Resource[IO, (TestServer, ServerApp.Prepared)] =
    for {
      fake <- FakeHomeAssistant.create(entities, config).toResource
      booted <- assemble(
        fake,
        workspace,
        ServerApp.prepareRenderers(_, workspace, None),
        windows = windows,
        refreshed = refreshed
      )
      slug <- booted.assembled.site.defaultPath.map(_.text).toResource
      ts <- inProcess(fake, slug, booted)
    } yield (ts, booted.assembled.prepared)

  private def stageWorkspace(
      slug: String,
      entrySource: String,
      entities: List[FixtureEntity],
      others: List[(String, String)],
      settings: String,
      bars: String = ""
  ): Resource[IO, os.Path] =
    for {
      tmp <- IO.blocking(os.temp.dir(prefix = "fh-workspace")).toResource
      _ <- IO.blocking {
        val _ = PklWorkspace.bootstrap(tmp, PklWorkspace.dumpOf(entities))
        val all = (slug -> entrySource) :: others
        all.foreach((s, source) => os.write.over(tmp / s"$s-entry.pkl", source))
        os.write.over(
          tmp / Site.EntryFile,
          all
            .map((s, _) => s"""  ["$s"] = import("$s-entry.pkl")""")
            .mkString(
              // Named: unnamed, the default is the first slug by NAME.
              s"""amends "@fh-dashboard/site.pkl"
                 |import "@fh-dashboard/components.pkl" as c
                 |import "@fh-home/dump.pkl" as dump
                 |
                 |$settings
                 |card = (c.frame) {
                 |$bars
                 |main = (c.islands) {
                 |default = "$slug"
                 |islands {
                 |""".stripMargin,
              "\n",
              "\n}\n}\n}\n"
            )
        )
      }.toResource
    } yield tmp

  /** [[resource]] with the real CDN behind the asset cache and an ember bind on
    * a loopback port, for the Playwright suites. State is still driven through
    * `fake.emit`.
    */
  def served(
      dashboard: Dashboard,
      entities: List[FixtureEntity],
      config: FakeConfig = FakeConfig(),
      windows: Server.SessionWindows = Server.SessionWindows.default,
      root: Dashboard = PklFixture.defaultSiteRoot
  ): Resource[IO, (TestServer, Uri)] =
    for {
      validated <- IO
        .fromEither(
          dashboard.validated
            .leftMap(errs => IllegalArgumentException(errs.mkString("; ")))
        )
        .toResource
      around <- rootFor(root, dashboard).toResource
      fake <- FakeHomeAssistant.create(entities, config).toResource
      dir <- tempDir("fh-workspace")
      // Public: a Playwright session cannot be handed a cookie before its first
      // navigation, and driving OAuth against a fake HA would test the fake.
      // The gate still runs, the wall-tablet case.
      booted <- assemble(
        fake,
        dir,
        startingWith(List(validated, around).map(_.withAccess(Access.Public))),
        cdnClient,
        windows
      )
      bound <- bind(fake, dashboard.slug, booted)
    } yield bound

  /** `root` as `Site` reads one: its rule is the site's default and not its
    * own, and it wears the theme `d` does.
    */
  private def rootFor(root: Dashboard, d: Dashboard): IO[Dashboard.Validated] =
    IO.fromEither(
      root
        .copy(theme = d.theme, access = None)
        .validated
        .leftMap(errs =>
          IllegalArgumentException(s"the site's root: ${errs.mkString("; ")}")
        )
    )

  private final case class Booted(
      assembled: ServerApp.Assembled,
      haUp: SignallingRef[IO, Boolean],
      watcher: FakeWatcher
  )

  // One per test JVM, so only the first served page pays for minifying.
  private lazy val minifiedStore: os.Path = os.temp.dir(prefix = "fh-minified")

  private def assemble(
      fake: FakeHomeAssistant,
      workspace: os.Path,
      prepare: HaFeed => IO[ServerApp.Prepared],
      assetsClient: Client[IO] = NoCdn,
      windows: Server.SessionWindows = Server.SessionWindows.default,
      minifier: Minifier = Minifier.none,
      historyClock: IO[java.time.Instant] = IO.realTimeInstant,
      otel: Telemetry.Otel = Telemetry.Otel.noop,
      // Whether a boot from the last dump is followed by a refresh. A fixture's
      // change drops attributes the dump holds, so a refresh reading it swaps
      // the dashboard under the test.
      refreshed: Boolean = false,
      languageServer: Option[LanguageServer] = None
  ): Resource[IO, Booted] =
    for {
      assetsDir <- tempDir("fh-assets")
      haUp <- SignallingRef[IO].of(true).toResource
      watcher <- FakeWatcher.create.toResource
      assembled <- ServerApp.assemble(
        ServerApp.Edges(
          workspace = workspace,
          haConnect = fakeConnect(fake, haUp),
          login = _ => IO.pure(fakeLogin(fake)),
          assetsClient = assetsClient,
          assetsDir = assetsDir,
          prepare = prepare(_).map(p =>
            p.copy(fromLastDump = p.fromLastDump && refreshed)
          ),
          trustedProxy = None,
          languageServer = languageServer,
          watchRegistry = false,
          otel = otel,
          loggerFactory = Logging.console,
          meters = Meters.noop,
          sourceWatcher = Resource.pure(watcher),
          sessionWindows = windows,
          minifier = minifier,
          historyClock = historyClock
        )
      )
    } yield Booted(assembled, haUp, watcher)

  private def inProcess(
      fake: FakeHomeAssistant,
      slug: String,
      booted: Booted
  ): Resource[IO, TestServer] = {
    val assembled = booted.assembled
    for {
      wsb <- WebSocketBuilder2[IO].toResource
      auth <- TestAuth.admitted(assembled.authSessions).toResource
      // Acquired after `assemble`, so the connect fibers are gone before the
      // server releases.
      supervisor <- Supervisor[IO]
      _ <- Resource.onFinalize(everyCardShown(assembled.site))
      clients <- Ref[IO].of(List.empty[LiveClient]).toResource
      link <- Ref[IO].of(Link()).toResource
    } yield new TestServer(
      fake,
      assembled.feed.store,
      assembled.server,
      slug,
      auth,
      assembled.sessions,
      assembled.site,
      assembled.app(wsb),
      assembled.feed.healthy,
      booted.haUp,
      booted.watcher,
      supervisor,
      clients,
      link
    )
  }

  /** A page goes on without a card that raised, so nothing else would say it. A
    * test that has one raise serves a subclass, which is left alone.
    */
  private def everyCardShown(site: LiveSite): IO[Unit] =
    site.live
      .flatMap(_.values.toList.traverse(_.renderer.get))
      .flatMap(
        _.flatMap(_.rendererOf)
          .filter(_.getClass == classOf[Renderer])
          .flatMap(_.failed)
          .traverse_((id, e) =>
            IO.raiseError(new AssertionError(s"$id could not be shown", e))
          )
      )

  private def bind(
      fake: FakeHomeAssistant,
      slug: String,
      booted: Booted
  ): Resource[IO, (TestServer, Uri)] =
    for {
      ts <- inProcess(fake, slug, booted)
      bound <- ServerApp
        .listening(host"127.0.0.1", port"0")
        .withHttpWebSocketApp(wsb =>
          through(booted.assembled.app(wsb), ts.link)
        )
        .build
    } yield (ts, bound.baseUri)

  /** `app` on a port of the caller's (`port"0"` takes a free one), for a suite
    * that stops the server and starts it again.
    */
  def listen(app: HttpApp[IO], at: Port): Resource[IO, Port] =
    ServerApp
      .listening(host"127.0.0.1", at)
      .withHttpApp(app)
      .build
      .map(s => Port.fromInt(s.address.getPort).getOrElse(at))

  /** The browser's link to the bound port, slowed on demand. */
  final case class Link(
      stallAt: Option[(String, FiniteDuration)] = None,
      navigateAnswer: FiniteDuration = 0.seconds
  )

  private def through(app: HttpApp[IO], link: Ref[IO, Link]): HttpApp[IO] =
    HttpApp[IO] { req =>
      val last = req.uri.path.segments.lastOption.map(_.encoded)
      app
        .run(req)
        .flatTap { _ =>
          link.get
            .flatMap(l => IO.sleep(l.navigateAnswer))
            .whenA(req.method == Method.POST && last.contains("navigate"))
        }
        .map(resp =>
          if last.contains("patch") then
            resp.withBodyStream(stalled(resp.body, link))
          else resp
        )
    }

  /** Split into SSE events, since one write can carry several frames. */
  private def stalled(
      body: fs2.Stream[IO, Byte],
      link: Ref[IO, Link]
  ): fs2.Stream[IO, Byte] =
    fs2.Stream
      .eval(
        (
          Queue.unbounded[IO, Option[(FiniteDuration, String)]],
          Ref[IO].of(0.seconds)
        ).tupled
      )
      .flatMap { (due, heldUntil) =>
        val written = body
          .through(fs2.text.utf8.decode)
          .flatMap(s => fs2.Stream.emits(s.split("(?<=\n\n)")))
          .evalMap(event =>
            for {
              now <- IO.monotonic
              hit <- link.modify(l =>
                l.stallAt match
                  case Some((marker, d)) if event.contains(marker) =>
                    (l.copy(stallAt = None), Some(d))
                  case _ => (l, None)
              )
              _ <- hit.traverse_(d => heldUntil.set(now + d))
              at <- heldUntil.get.map(_ max now)
              _ <- due.offer(Some(at -> event))
            } yield ()
          )
          .onFinalize(due.offer(None))
        fs2.Stream
          .fromQueueNoneTerminated(due)
          .evalMap((at, event) =>
            IO.monotonic
              .flatMap(now => IO.sleep((at - now) max 0.seconds))
              .as(event)
          )
          .through(fs2.text.utf8.encode)
          .concurrently(written)
      }

  /** The first is the site's default. */
  private def startingWith(
      validated: List[Dashboard.Validated],
      paths: Option[SitePaths] = None
  ): HaFeed => IO[ServerApp.Prepared] =
    _ =>
      IO.pure(
        ServerApp.Prepared(
          validated.map(v => v.dashboard.slug -> Right(v)).toMap,
          paths.getOrElse(
            SitePaths.flat(validated.headOption.map(_.dashboard.slug))
          ),
          Set.empty,
          validated.headOption.map(v => Site.Defaults(v.worn, v.access))
        )
      )

  private def tempDir(prefix: String): Resource[IO, os.Path] =
    IO.blocking(os.temp.dir(prefix = prefix)).toResource

  /** Up until [[TestServer.haDown]]; after it, a reconnect waits forever. */
  private def fakeConnect(
      fake: FakeHomeAssistant,
      up: SignallingRef[IO, Boolean]
  ): HaFeed.Connect =
    Resource
      .eval(up.waitUntil(identity))
      .as((fake, up.waitUntil(!_)))

  /** HA's token endpoint mints for any grant, and a user's connection is the
    * same fake, so a tap made as a user lands where one made as the instance
    * does.
    */
  private def fakeLogin(fake: FakeHomeAssistant): ServerApp.HaLogin =
    ServerApp.HaLogin(
      new HaOAuth(
        uri"http://ha.test",
        uri"http://ha.test",
        Client.fromHttpApp(HttpApp[IO] { req =>
          if req.uri.path.renderString.endsWith("/auth/token") then
            Ok(
              """{"access_token":"minted","refresh_token":"r2","expires_in":1800}"""
            )
          else NotFound()
        })
      ),
      _ => Resource.pure(HomeAssistantApi.fromWs(fake)),
      _ =>
        (domain, service, target, data) =>
          HomeAssistantApi
            .fromWs(fake)
            .callService(domain, service, target, data)
            .void
    )

  /** Every asset answers empty, so no in-process test reaches the network. */
  private val NoCdn: Client[IO] =
    Client.fromHttpApp(HttpApp.pure(Response[IO](Status.Ok)))

  // The CDN, each file fetched once per test JVM: a theme is some twenty, one
  // after the other, and every browser test serves one.
  private lazy val cdnClient: Client[IO] = {
    val cdn = JdkHttpClient[IO](java.net.http.HttpClient.newHttpClient())
    val fetched = TrieMap.empty[Uri, Array[Byte]]
    Client.fromHttpApp(
      HttpApp(req =>
        IO(fetched.get(req.uri))
          .flatMap(
            _.fold(
              cdn
                .expect[Array[Byte]](req)
                .flatTap(file => IO(fetched.update(req.uri, file)))
            )(IO.pure)
          )
          .map(Response[IO]().withEntity(_))
      )
    )
  }
}
