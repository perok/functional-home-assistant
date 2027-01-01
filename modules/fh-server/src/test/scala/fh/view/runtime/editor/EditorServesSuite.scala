package fh.view.runtime.editor

import fh.view.fetch.FetchRequest
import io.circe.Json
import cats.effect.{IO, Ref, Resource}
import fh.view.auth.{AuthGate, AuthSessions, SessionStore}
import cats.syntax.all.*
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
      /** The address of an instance, while it is held. */
      val opened: Resource[IO, String],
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
      mounts
        .place(
          EditorProvider.on(
            EditorProvider.Needs(
              Draft.open(
                ws.dir,
                ws.site,
                reads,
                Minifier.none,
                Logging.console.getLoggerFromName("draft")
              ),
              draft =>
                Resource.eval(
                  shown.complete(draft.shown).as(Preview.Pages(pages, open.get))
                ),
              ws.dir,
              ws.site,
              None
            )
          )
        )
        .open
        .evalMap(
          _.answer(FetchRequest("editor", "build", Json.Null))
            .flatMap(_.data.hcursor.get[String]("draft").liftTo[IO])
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
        page <- s.opened.use { at =>
          val page = s"$at/d/home"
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
      s.opened.use { at =>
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
      s.opened.use { at =>
        for {
          _ <- s.get(s"$at/d/home")
          _ <- s.open.set(Set(PagePath(List("home"))))
          _ <- s.get(s"$at/d/away")
          names <- s.shown.flatMap(_.names)
        } yield assertEquals(names, List("away", "home"))
      }
    )
  }

  test("there is no socket where there is no language server") {
    served.use(s =>
      s.opened.use(at =>
        assertIO(
          s.get(s"$at/lsp").map(_.status),
          Status.NotFound
        )
      )
    )
  }
}
