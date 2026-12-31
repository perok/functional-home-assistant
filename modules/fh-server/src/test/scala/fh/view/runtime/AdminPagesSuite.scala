package fh.view.runtime

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.auth.{AuthGate, AuthSessions, SessionStore}
import fh.view.build.{AdminSite, Site}
import fh.view.model.{Access, PagePath}
import fh.view.testkit.TestAuth
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

/** Who answers what under `/admin`, over routes that only say what they were
  * asked for. That it is there beside a broken site is `ServerAppSuite`'s, and
  * the editor on it `EditorSmokeSuite`'s.
  */
class AdminPagesSuite extends CatsEffectSuite {

  private val Ingress = CIString("X-Ingress-Path")

  private final class Asked(all: HttpApp[IO], auth: TestAuth) {
    def apply(
        path: String,
        as: Option[String] = Some(auth.defaultSession)
    ): IO[Response[IO]] = {
      val req = Request[IO](Method.GET, Uri.unsafeFromString(path))
        .putHeaders(Header.Raw(Ingress, "/in"))
      all.run(as.fold(req)(req.addCookie(AuthSessions.CookieName, _)))
    }

    def said(path: String): IO[String] = apply(path).flatMap(_.as[String])

    def guest: IO[String] = auth.sessionFor(TestAuth.guest)
  }

  private def saying(who: String): HttpRoutes[IO] = HttpRoutes.of[IO] { req =>
    val base = req.headers.get(Ingress).fold("")(_.head.value)
    IO.pure(Response[IO]().withEntity(s"$who: ${req.uri} under $base"))
  }

  private val asked: Resource[IO, Asked] = Resource.eval(
    for {
      sessions <- AuthSessions.create(SessionStore.ephemeral)
      auth <- TestAuth.admitted(sessions)
      gate = AuthGate(
        sessions,
        _ => IO.raiseError(new Exception("no HA here")),
        _ => IO.pure(Access.Public)
      )
      admin = AdminPages(gate, IO.unit, saying("pages"))
    } yield Asked(admin.routes(saying("own")).orNotFound, auth)
  )

  test("a page and what it loads are the site's, under its own base") {
    asked.use(ask =>
      for {
        _ <- assertIO(
          ask.said("/admin/d/edit?file=a.pkl"),
          "pages: /d/edit?file=a.pkl under /in/admin"
        )
        _ <- assertIO(
          ask.said("/admin/sse/dashboard/edit/patch"),
          "pages: /sse/dashboard/edit/patch under /in/admin"
        )
      } yield ()
    )
  }

  test("what the editor asks is asked of the server itself") {
    asked.use(ask =>
      for {
        _ <- assertIO(
          ask.said("/admin/edit/files"),
          "own: /edit/files under /in/admin"
        )
        _ <- assertIO(
          ask.said("/admin/lsp/pkl"),
          "own: /lsp/pkl under /in/admin"
        )
        _ <- assertIO(
          ask.said("/admin/system/dump/refresh"),
          "own: /system/dump/refresh under /in/admin"
        )
      } yield ()
    )
  }

  test("it is an admin's, and a page sends who is not logged in to do so") {
    asked.use(ask =>
      for {
        guest <- ask.guest
        page <- ask("/admin/d/edit", None)
        _ = assertEquals(page.status, Status.SeeOther)
        _ <- assertIO(
          ask("/admin/d/edit", Some(guest)).map(_.status),
          Status.Forbidden
        )
        _ <- assertIO(
          ask("/admin/sse/navigate", None).map(_.status),
          Status.Unauthorized
        )
      } yield ()
    )
  }

  test("the short addresses go to the editor, with the file they name") {
    asked.use(ask =>
      List("/edit", "/admin/edit", "/admin").traverse_(short =>
        ask(s"$short?file=a.pkl").map { r =>
          assertEquals(r.status, Status.SeeOther, clue = short)
          assertEquals(
            r.headers.get[headers.Location].map(_.uri.renderString),
            Some("/in/admin/d/edit?file=a.pkl"),
            clue = short
          )
        }
      )
    )
  }

  test("the site in the jar compiles, for admins, and opens on the editor") {
    AdminSite.json.flatMap(Site.decode(_)).map { site =>
      assertEquals(
        site.islands.collect { case (name, Left(why)) => name -> why },
        Nil
      )
      assertEquals(site.defaults.access, Access.Admin)
      assertEquals(
        site.paths.at(PagePath.default).map(_.path),
        Some(PagePath(List("edit")))
      )
    }
  }
}
