package fh.view.runtime.editor

import cats.effect.{IO, Resource}
import fh.view.auth.{AuthGate, AuthSessions, SessionStore}
import fh.view.build.Minifier
import fh.view.model.Access
import fh.view.runtime.session.LiveSite
import fh.view.telemetry.Logging
import fh.view.testkit.TestAuth
import fs2.concurrent.SignallingRef
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

/** A draft's addresses, over pages that only say what they were asked for. What
  * a draft shows is `DraftSuite`'s, and the two with a server round them
  * `EditorSmokeSuite`'s.
  */
class DraftRoutesSuite extends CatsEffectSuite {

  import DraftFixture.*

  override val munitIOTimeout: Duration = 2.minutes

  private val Ingress = CIString("X-Ingress-Path")

  private final class Routes(
      drafts: DraftRoutes,
      val auth: TestAuth,
      val shown: IO[LiveSite]
  ) {
    def run(req: Request[IO], as: Option[String]): IO[Response[IO]] = {
      val asked = req.putHeaders(Header.Raw(Ingress, "/in"))
      drafts.routes.orNotFound.run(
        as.fold(asked)(asked.addCookie(AuthSessions.CookieName, _))
      )
    }

    def get(
        path: String,
        as: Option[String] = Some(auth.defaultSession)
    ): IO[Response[IO]] =
      run(Request[IO](Method.GET, Uri.unsafeFromString(path)), as)

    /** A page's draft. */
    def opened: Resource[IO, Draft] = drafts.opened
  }

  private val routes: Resource[IO, Routes] =
    for {
      ws <- workspace
      reads <- Resource.eval(
        SignallingRef[IO].of(Map.empty[String, Set[String]])
      )
      sessions <- Resource.eval(AuthSessions.create(SessionStore.ephemeral))
      auth <- Resource.eval(TestAuth.admitted(sessions))
      shown <- Resource.eval(IO.deferred[LiveSite])
      gate = AuthGate(
        sessions,
        _ => IO.raiseError(new Exception("no HA here")),
        _ => IO.pure(Access.Public)
      )
      pages = HttpRoutes.of[IO] { req =>
        val base = req.headers.get(Ingress).fold("")(_.head.value)
        IO.pure(Response[IO]().withEntity(s"${req.uri} under $base"))
      }
    } yield Routes(
      DraftRoutes(
        gate,
        Draft.open(
          ws.dir,
          ws.site,
          reads,
          Minifier.none,
          Logging.console.getLoggerFromName("draft")
        ),
        (_, site) => Resource.eval(shown.complete(site).as(pages))
      ),
      auth,
      shown.get
    )

  test("it is an admin's, and ends with the page whose it is") {
    routes.use { r =>
      for {
        guest <- r.auth.sessionFor(TestAuth.guest)
        page <- r.opened.use { d =>
          val page = s"/edit/draft/${d.id}/d/home"
          for {
            _ <- assertIO(r.get(page).map(_.status), Status.Ok)
            _ <- assertIO(r.get(page, None).map(_.status), Status.Unauthorized)
            _ <- assertIO(
              r.get(page, Some(guest)).map(_.status),
              Status.Forbidden
            )
          } yield page
        }
        _ <- assertIO(r.get(page).map(_.status), Status.NotFound)
      } yield ()
    }
  }

  test("a page is the draft's own, under the draft's address") {
    routes.use(r =>
      r.opened.use { d =>
        val id = d.id
        val base = s"/in/edit/draft/$id"
        for {
          _ <- assertIO(
            r.get(s"/edit/draft/$id/d/home?x=1").flatMap(_.as[String]),
            s"/d/home?x=1&edit=1 under $base"
          )
          _ <- assertIO(
            r.shown.flatMap(_.rendererFor("home")).map(_.isDefined),
            true
          )
          _ <- assertIO(
            r.get(s"/edit/draft/$id/events").flatMap(_.as[String]),
            s"/events under $base"
          )
        } yield ()
      }
    )
  }

  test("what can be added is of the unsaved text") {
    routes.use(r =>
      r.opened.use { d =>
        val at = s"/edit/draft/${d.id}"
        val helper =
          """import "@fh-dashboard/components.pkl" as c
            |word = "helped"
            |function mine(): c.LayoutNode = c.title("x")
            |""".stripMargin
        for {
          _ <- d.write(Map("helper.pkl" -> helper))
          all <- r.get(s"$at/catalogue").flatMap(_.as[Json])
        } yield assert(
          all.hcursor
            .get[List[Json]]("cards")
            .exists(_.exists(_.hcursor.get[String]("name").contains("mine")))
        )
      }
    )
  }

  test("what can be added is there at once the next time, saved text's alone") {
    val mine = """import "@fh-dashboard/components.pkl" as c
                 |word = "helped"
                 |function mine(): c.LayoutNode = c.title("x")
                 |""".stripMargin
    routes.use { r =>
      def kept(id: String) =
        r.get(s"/edit/draft/$id/catalogue/kept").flatMap(_.as[Json]).map { k =>
          (
            k.hcursor
              .downField("catalogue")
              .get[List[Json]]("cards")
              .toOption
              .map(_.flatMap(_.hcursor.get[String]("name").toOption)),
            k.hcursor.get[Boolean]("holds")
          )
        }
      def look(id: String) =
        r.get(s"/edit/draft/$id/catalogue").map(_.status)
      for {
        saved <- r.opened.use { d =>
          val id = d.id
          for {
            _ <- assertIO(kept(id), (None, Right(false)))
            _ <- assertIO(look(id), Status.Ok)
            first <- kept(id)
            _ = assertEquals(first._2, Right(true))
            _ <- d.write(Map("home.pkl" -> island("other")))
            _ <- assertIO(kept(id), first)
            _ <- d.write(Map("helper.pkl" -> mine))
            _ <- assertIO(kept(id), (first._1, Right(false)))
            _ <- assertIO(look(id), Status.Ok)
            now <- kept(id)
            _ = assert(now._1.exists(_.contains("mine")), clue = now)
            _ = assertEquals(now._2, Right(true))
          } yield first
        }
        _ <- r.opened.use(d => assertIO(kept(d.id), saved))
      } yield ()
    }
  }
}
