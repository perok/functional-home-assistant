package fh.view.runtime

import api.homeassistant.ws.domain.HaUser
import cats.effect.IO
import cats.syntax.all.*
import fh.view.testkit.{DumpOnTimeout, HouseFixture, TestAuth}
import org.http4s.{Method, Request, ServerSentEvent}

import scala.concurrent.duration.*

/** An access rule as a condition in a Pkl entry: whom it shows a card to, and a
  * page whose viewer's role changes. The page is public, so its own rule never
  * is what decides.
  */
class AccessConditionSuite extends DumpOnTimeout {

  private def entry(condition: String) =
    s"""amends "@fh-dashboard/entry.pkl"
      |
      |import "@fh-dashboard/components.pkl" as c
      |import "@fh-dashboard/hass.pkl"
      |
      |local them: hass.User = new {
      |  user_id = "${TestAuth.guest.id}"
      |  user_name = "${TestAuth.guest.name}"
      |  is_admin = false
      |  is_owner = false
      |}
      |
      |access = c.access.public
      |
      |card = (c.column) {
      |  children {
      |    c.iff($condition).then(c.title("For admins")).`else`(c.title("For the rest"))
      |  }
      |}
      |""".stripMargin

  private def withServer[A](
      f: TestDashboard => IO[A],
      condition: String = "c.access.admin"
  ): IO[A] =
    TestDashboard
      .fromWorkspace("home", entry(condition), List(HouseFixture.kitchenLight))
      .use(f)
      .timeout(60.seconds)

  private val Admin = "For admins"
  private val Rest = "For the rest"

  private def shown(text: String): List[String] =
    List(Admin, Rest).filter(text.contains)

  // The admin again last: nothing another was shown is handed on.
  List(
    "c.access.admin" -> List(Admin, Rest, Rest, Admin),
    "c.access.users(List(them))" -> List(Rest, Admin, Rest, Rest),
    "c.access.authenticated" -> List(Admin, Admin, Rest, Admin),
    "c.access.public" -> List(Admin, Admin, Admin, Admin),
    "c.access.admin.or(c.access.users(List(them))).not()" ->
      List(Rest, Rest, Admin, Rest)
  ).foreach((condition, expected) =>
    test(s"$condition shows an admin, a user, nobody and the admin their own") {
      withServer(
        ts =>
          for {
            user <- ts.auth.sessionFor(TestAuth.guest)
            admin = Some(ts.auth.defaultSession)
            pages <- List(admin, Some(user), None, admin)
              .traverse(as => ts.page(as = as))
          } yield {
            assertEquals(pages.flatMap(shown), expected, clue = pages.head)
            // Who somebody is stays on the server.
            assert(!pages.exists(_.contains(TestAuth.admin.id)))
          },
        condition
      )
    }
  )

  test("an open page follows its viewer's role, and is not reloaded") {
    withServer { ts =>
      for {
        id <- ts.auth.sessionFor(TestAuth.admin)
        page <- ts.page(as = Some(id)).map(TestDashboard.Document.of)
        told <- toldUntilRest(ts, page, id).start
        _ <- ts.awaitLive()
        _ <- ts.auth.sessions.renew(id, demoted, "test-refresh")
        text <- told.joinWithNever
      } yield {
        assertEquals(shown(text), List(Rest))
        assert(!text.contains("_reload"), clue = text)
      }
    }
  }

  test("a page that comes back to another role is painted for that one") {
    withServer { ts =>
      for {
        id <- ts.auth.sessionFor(TestAuth.admin)
        page <- ts.page(as = Some(id)).map(TestDashboard.Document.of)
        _ <- ts.auth.sessions.renew(id, demoted, "test-refresh")
        text <- toldUntilRest(ts, page, id)
      } yield assertEquals(shown(text), List(Rest))
    }
  }

  /** What the page's stream says, up to what is for those who are no admin. */
  private def toldUntilRest(
      ts: TestDashboard,
      page: TestDashboard.Document,
      as: String
  ): IO[String] =
    ts.run(Request[IO](Method.GET, page.stream), as = Some(as))
      .flatMap(
        _.body
          .through(ServerSentEvent.decoder[IO])
          .takeThrough(!_.data.exists(_.contains(Rest)))
          .compile
          .toList
      )
      .map(_.mkString)
      .timeout(30.seconds)

  private val demoted: HaUser =
    TestAuth.admin.copy(is_admin = false, is_owner = false)
}
