package fh.view.runtime.editor

import cats.effect.std.Queue
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.auth.{AuthGate, AuthSessions, SessionStore}
import fh.view.build.Minifier
import fh.view.model.Access
import fh.view.runtime.session.LiveSite
import fh.view.telemetry.Logging
import fh.view.testkit.TestAuth
import fs2.concurrent.SignallingRef
import io.circe.Json
import io.circe.syntax.*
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
      all: HttpApp[IO],
      val auth: TestAuth,
      val shown: IO[LiveSite]
  ) {
    def run(req: Request[IO], as: Option[String]): IO[Response[IO]] = {
      val asked = req.putHeaders(Header.Raw(Ingress, "/in"))
      all.run(
        as.fold(asked)(asked.addCookie(AuthSessions.CookieName, _))
      )
    }

    def get(
        path: String,
        as: Option[String] = Some(auth.defaultSession)
    ): IO[Response[IO]] =
      run(Request[IO](Method.GET, Uri.unsafeFromString(path)), as)

    /** An open `/edit`: its draft's name, and what it is told next. */
    def opened: Resource[IO, (String, IO[Json])] =
      for {
        told <- Resource.eval(Queue.unbounded[IO, Json])
        resp <- Resource.eval(get("/edit/draft"))
        _ <- resp.body
          .through(ServerSentEvent.decoder[IO])
          .mapFilter(_.data)
          .evalMap(d => IO.fromEither(io.circe.parser.parse(d)))
          .foreach(told.offer)
          .compile
          .drain
          .background
        first <- Resource.eval(told.take)
        id <- Resource.eval(IO.fromEither(first.hcursor.get[String]("id")))
      } yield (id, told.take)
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
      ).routes.orNotFound,
      auth,
      shown.get
    )

  test("it is an admin's, and ends with the page that asked for it") {
    routes.use { r =>
      for {
        guest <- r.auth.sessionFor(TestAuth.guest)
        page <- r.opened.use { (id, _) =>
          val page = s"/edit/draft/$id/d/home"
          for {
            _ <- assertIO(r.get(page).map(_.status), Status.Ok)
            _ <- assertIO(r.get(page, None).map(_.status), Status.Unauthorized)
            _ <- assertIO(
              r.get(page, Some(guest)).map(_.status),
              Status.Forbidden
            )
            _ <- assertIO(
              r.get("/edit/draft", Some(guest)).map(_.status),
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
      r.opened.use { (id, _) =>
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

  test("what is sent is built, why not is told, and a card has its line") {
    routes.use(r =>
      r.opened.use { (id, told) =>
        val at = s"/edit/draft/$id"
        def send(text: String): IO[Json] =
          r.run(
            Request[IO](Method.PUT, Uri.unsafeFromString(at))
              .withEntity(Map("home.pkl" -> text).asJson),
            Some(r.auth.defaultSession)
          ).map(resp => assertEquals(resp.status, Status.NoContent)) *>
            r.get(s"$at/settled").flatMap(_.as[Json])
        for {
          _ <- r.get(s"$at/d/home")
          _ <- assertIO(told, Json.obj("problem" -> Json.Null))
          _ <- assertIO(
            send(island("x", "c.nope(1)")),
            Json.obj("builds" -> false.asJson)
          )
          why <- told.iterateUntil(
            _.hcursor.downField("problem").focus.exists(!_.isNull)
          )
          _ = assertEquals(
            why.hcursor
              .downField("problem")
              .downField("places")
              .downArray
              .get[Int]("line"),
            Right(8)
          )
          _ <- assertIO(
            send("// above\n" + island("x")),
            Json.obj("builds" -> true.asJson)
          )
          card <- r
            .get(s"$at/edit/card?file=home.pkl&line=7&column=3")
            .flatMap(_.as[Json])
          name = card.hcursor.get[String]("card").toOption.get
          place <- r
            .get(s"$at/edit/node/home/$name/source")
            .flatMap(_.as[Json])
        } yield {
          assertEquals(place.hcursor.get[String]("file"), Right("home.pkl"))
          assertEquals(place.hcursor.get[Int]("line"), Right(7))
          assertEquals(place.hcursor.get[String]("card"), Right(name))
        }
      }
    )
  }

  test("what can be added is of the unsaved text") {
    routes.use(r =>
      r.opened.use { (id, _) =>
        val at = s"/edit/draft/$id"
        val helper =
          """import "@fh-dashboard/components.pkl" as c
            |word = "helped"
            |function mine(): c.LayoutNode = c.title("x")
            |""".stripMargin
        for {
          _ <- r.run(
            Request[IO](Method.PUT, Uri.unsafeFromString(at))
              .withEntity(Map("helper.pkl" -> helper).asJson),
            Some(r.auth.defaultSession)
          )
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
      def write(id: String, texts: (String, String)*) =
        r.run(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/edit/draft/$id"))
            .withEntity(texts.toMap.asJson),
          Some(r.auth.defaultSession)
        )
      for {
        saved <- r.opened.use { (id, _) =>
          for {
            _ <- assertIO(kept(id), (None, Right(false)))
            _ <- assertIO(look(id), Status.Ok)
            first <- kept(id)
            _ = assertEquals(first._2, Right(true))
            _ <- write(id, "home.pkl" -> island("other"))
            _ <- assertIO(kept(id), first)
            _ <- write(id, "helper.pkl" -> mine)
            _ <- assertIO(kept(id), (first._1, Right(false)))
            _ <- assertIO(look(id), Status.Ok)
            now <- kept(id)
            _ = assert(now._1.exists(_.contains("mine")), clue = now)
            _ = assertEquals(now._2, Right(true))
          } yield first
        }
        _ <- r.opened.use((id, _) => assertIO(kept(id), saved))
      } yield ()
    }
  }
}
