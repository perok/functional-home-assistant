package fh.view.runtime.editor

import cats.effect.{IO, Ref, Resource}
import fh.view.auth.{AuthGate, AuthSessions, SessionStore}
import fh.view.build.Minifier
import fh.view.model.{Access, PagePath}
import fh.view.runtime.Mounts
import fh.view.runtime.session.LiveSite
import fh.view.telemetry.Logging
import fh.view.testkit.TestAuth
import fs2.concurrent.SignallingRef
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

/** The addresses an editor's provider has, over pages that only say what they
  * were asked for. What a draft shows is `DraftSuite`'s, the socket
  * `LspSocketSuite`'s, and the two with a server round them
  * `EditorSmokeSuite`'s.
  */
class EditorServesSuite extends CatsEffectSuite {

  import DraftFixture.*

  override val munitIOTimeout: Duration = 2.minutes

  private val Ingress = CIString("X-Ingress-Path")

  private final class Served(
      val opened: Resource[IO, Draft],
      mounts: Mounts,
      val auth: TestAuth,
      val shown: IO[LiveSite],
      val open: Ref[IO, Set[PagePath]]
  ) {
    def get(
        path: String,
        as: Option[String] = Some(auth.defaultSession)
    ): IO[Response[IO]] = {
      val asked = Request[IO](Method.GET, Uri.unsafeFromString(s"/$path"))
        .putHeaders(Header.Raw(Ingress, "/in"))
      // No socket builder: none of these asks for a socket that is there.
      mounts
        .routes(null)
        .orNotFound
        .run(as.fold(asked)(asked.addCookie(AuthSessions.CookieName, _)))
    }
  }

  private val served: Resource[IO, Served] =
    for {
      ws <- workspace
      reads <- Resource.eval(
        SignallingRef[IO].of(Map.empty[String, Set[String]])
      )
      sessions <- Resource.eval(AuthSessions.create(SessionStore.ephemeral))
      auth <- Resource.eval(TestAuth.admitted(sessions))
      shown <- Resource.eval(IO.deferred[LiveSite])
      open <- Resource.eval(Ref[IO].of(Set.empty[PagePath]))
      mounts <- Resource.eval(
        Mounts.create(
          AuthGate(
            sessions,
            _ => IO.raiseError(new Exception("no HA here")),
            _ => IO.pure(Access.Public)
          )
        )
      )
      pages = HttpRoutes.of[IO] { req =>
        val base = req.headers.get(Ingress).fold("")(_.head.value)
        IO.pure(Response[IO]().withEntity(s"${req.uri} under $base"))
      }
    } yield Served(
      EditorServes.opened(
        Draft.open(
          ws.dir,
          ws.site,
          reads,
          Minifier.none,
          Logging.console.getLoggerFromName("draft")
        ),
        (_, site) =>
          Resource.eval(
            shown.complete(site).as(EditorServes.Pages(pages, open.get))
          ),
        None,
        ws.dir,
        mounts
      ),
      mounts,
      auth,
      shown.get,
      open
    )

  test("a preview is an admin's, and ends with the draft") {
    served.use { s =>
      for {
        guest <- s.auth.sessionFor(TestAuth.guest)
        page <- s.opened.use { d =>
          val page = s"${EditorServes.previewOf(d)}/d/home"
          for {
            _ <- assertIO(s.get(page).map(_.status), Status.Ok)
            _ <- assertIO(s.get(page, None).map(_.status), Status.Unauthorized)
            _ <- assertIO(
              s.get(page, Some(guest)).map(_.status),
              Status.Forbidden
            )
          } yield page
        }
        _ <- assertIO(s.get(page).map(_.status), Status.NotFound)
      } yield ()
    }
  }

  test("a page is the draft's own, under the draft's address") {
    served.use(s =>
      s.opened.use { d =>
        val at = EditorServes.previewOf(d)
        for {
          _ <- assertIO(
            s.get(s"$at/d/home?x=1").flatMap(_.as[String]),
            s"/d/home?x=1&edit=1 under /in/$at"
          )
          _ <- assertIO(
            s.shown.flatMap(_.rendererFor("home")).map(_.isDefined),
            true
          )
          _ <- assertIO(
            s.get(s"$at/events").flatMap(_.as[String]),
            s"/events under /in/$at"
          )
        } yield ()
      }
    )
  }

  test("a page asked for leaves those that are open") {
    served.use(s =>
      s.opened.use { d =>
        val at = EditorServes.previewOf(d)
        for {
          _ <- s.get(s"$at/d/home")
          _ <- s.open.set(Set(PagePath(List("home"))))
          _ <- s.get(s"$at/d/away")
          names <- d.shown.names
        } yield assertEquals(names, List("away", "home"))
      }
    )
  }

  test("there is no socket where there is no language server") {
    served.use(s =>
      s.opened.use(d =>
        assertIO(
          s.get(EditorServes.languageServerOf(d)).map(_.status),
          Status.NotFound
        )
      )
    )
  }
}
