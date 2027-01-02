package fh.view.runtime

import fh.view.testkit.TestLog
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fh.view.FHError
import fh.view.build.{AdminSite, Minifier, Site}
import fh.view.model.{Access, PagePath}
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.implicits.*

/** Which site a request is for, over two that only say what they were asked.
  * That it is there beside a broken site is `ServerAppSuite`'s, and the editor
  * on it `EditorSmokeSuite`'s.
  */
class AdminPagesSuite extends CatsEffectSuite {

  private def saying(who: String): HttpRoutes[IO] =
    HttpRoutes.of[IO] { req =>
      req.bodyText.compile.string
        .map(body => Response[IO]().withEntity(s"$who: ${req.uri} $body".trim))
    }

  private def asking(loaded: IO[Unit] = IO.unit): Request[IO] => IO[String] = {
    val app = AdminPages(
      List(PagePath(List("ours")), PagePath(List("ours", "edit"))),
      loaded,
      saying("ours"),
      name => IO.pure(name == "ours.css"),
      conn => IO.pure(conn == "our-page")
    ).routes(saying("own")).orNotFound
    app.run(_).flatMap(_.as[String])
  }

  private def get(path: String) =
    Request[IO](Method.GET, Uri.unsafeFromString(path))

  private def post(path: String, body: String) =
    Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(body)

  test("a page, its stream and its files are the site's that has them") {
    val ask = asking()
    List(
      "/d/ours" -> "ours",
      "/d/ours/edit?file=a.pkl" -> "ours",
      "/sse/dashboard/ours/edit/patch" -> "ours",
      "/assets/ours.css" -> "ours",
      "/" -> "own",
      "/d/home" -> "own",
      "/d/home/ours" -> "own",
      "/sse/dashboard/home/patch" -> "own",
      "/assets/other.css" -> "own",
      "/web/app.js" -> "own",
      // An island's own, whatever its name: only a path has keys.
      "/sse/dashboard/ours/recover" -> "own"
    ).traverse_((path, whose) =>
      assertIO(ask(get(path)), s"$whose: $path", clue = path)
    )
  }

  test("what a page posts is for the site it is of, and is read there too") {
    val ask = asking()
    def says(conn: String) = s"""{"conn":"$conn"}"""
    List(
      ("/sse/navigate", says("our-page"), "ours"),
      ("/sse/call/x/y", says("our-page"), "ours"),
      ("/sse/navigate", says("another"), "own"),
      ("/sse/call/x/y", "", "own"),
      // Not a page's: `fh push` and the editor's.
      ("/system/push/x", says("our-page"), "own")
    ).traverse_((path, body, whose) =>
      assertIO(
        ask(post(path, body)),
        s"$whose: $path $body".trim,
        clue = (path, body)
      )
    )
  }

  test("a post longer than any page's is not read to its end") {
    val endless = Request[IO](Method.POST, uri"/sse/navigate")
      .withBodyStream(fs2.Stream.constant[IO, Byte]('a'.toByte, 65536))
    interceptIO[FHError](asking()(endless)).map(e =>
      assertEquals(e.status, 413)
    )
  }

  test("the site is loaded by the first of its pages, or their streams") {
    for {
      loads <- Ref[IO].of(0)
      ask = asking(loads.update(_ + 1))
      _ <- List("/d/home", "/assets/ours.css").traverse_(p => ask(get(p)))
      _ <- assertIO(loads.get, 0)
      _ <- ask(get("/d/ours/edit"))
      _ <- ask(get("/sse/dashboard/ours/edit/patch"))
      _ <- assertIO(loads.get, 2)
    } yield ()
  }

  test("the site in the jar compiles, for admins, and opens on the editor") {
    Site
      .decode(
        AdminSite.json,
        beside = Nil,
        providers = ShippedProviders.all,
        log = TestLog.log,
        minifier = Minifier.none
      )
      .map { site =>
        assertEquals(
          site.islands.collect { case (name, Left(why)) => name -> why },
          Nil
        )
        assertEquals(site.defaults.access, Access.Admin)
        assertEquals(AdminSite.editor.url, "d/admin/edit")
        assert(AdminSite.pages.contains(AdminSite.editor))
      }
  }
}
