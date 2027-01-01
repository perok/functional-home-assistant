package fh.view.runtime

import fh.view.model.SitePaths
import fh.view.testkit.DumpOnTimeout

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fh.view.runtime.editor.LanguageServer
import fh.view.runtime.http.Server
import fh.view.telemetry.Logging
import fs2.concurrent.SignallingRef
import fh.view.build.{Pins, Site}
import fh.view.testkit.{FakeConfig, HouseFixture, PklWorkspace, Scene, TestAuth}
import org.http4s.*

import scala.concurrent.duration.*
import org.http4s.syntax.literals.*
import org.typelevel.ci.{CIString, CIStringSyntax}

/** The startup path: a workspace whose entrypoint cannot evaluate still boots,
  * registers the failure (its error page at `/`), and the site's `default`
  * picks the slug. Through [[ServerApp.assemble]].
  */
class ServerAppSuite extends DumpOnTimeout {

  test("workspaceDir: the argument wins, the env is the fallback") {
    assertEquals(
      ServerApp.workspaceDir(List("scratch/ws"), None),
      Right("scratch/ws")
    )
    assertEquals(
      ServerApp.workspaceDir(List("scratch/ws"), Some("/from/env")),
      Right("scratch/ws")
    )
    assertEquals(
      ServerApp.workspaceDir(Nil, Some("/from/env")),
      Right("/from/env")
    )
  }

  test("workspaceDir: a workspace is never guessed") {
    // No default: a relative fallback booted green on a fresh empty workspace,
    // so a mistyped path looked like it worked.
    List(None, Some("")).foreach { env =>
      val none = ServerApp.workspaceDir(Nil, env)
      assert(none.isLeft, clue = env)
      assert(none.left.exists(_.contains("DASHBOARDS_DIR")), clue = none)
    }

    // Refused, not ignored: an unquoted path with a space, or a glob matching
    // two directories, served a workspace nobody named.
    val two = ServerApp.workspaceDir(List("my", "workspace"), None)
    assert(two.isLeft, clue = two)
    // The shell already ate the quoting, so the message names what it got.
    assert(two.left.exists(_.contains("my, workspace")), clue = two)
  }

  test("a broken entrypoint registers one failed dashboard") {
    allFailed.use { case (prepared, _) =>
      IO {
        assertEquals(prepared.built, Nil)
        // Nothing evaluated, so one failure under the name the root looks for.
        assertEquals(prepared.failed.map(_._1), List(SitePaths.DefaultKey))
        assert(prepared.failed.forall(_._2.nonEmpty))
      }
    }
  }

  test("a broken entrypoint still boots: error page at / and /d/:slug") {
    allFailed.use { case (prepared, app) =>
      val failedMsg = prepared.failed.head._2
      for {
        root <- get(app, "/")
        broken <- get(app, s"/d/${SitePaths.DefaultKey}")
        unknown <- get(app, "/d/unknown")
        base <- get(app, "/system/pkl/base.pkl")
        edit <- get(app, "/d/admin/edit")
      } yield {
        assertEquals(root._1, Status.Ok)
        assert(root._2.contains("failed to build"), clue = root._2)
        assertEquals(broken._1, Status.Ok)
        assert(broken._2.contains(htmlEscape(failedMsg)), clue = broken._2)
        assertEquals(unknown._1, Status.NotFound)
        assertEquals(base._1, Status.Ok)
        assertEquals(edit._1, Status.Ok)
        // With a draft of its own, and why there is no site to preview.
        assert(
          edit._2.contains("<fh-editor told=\"{&quot;draft&quot;:&quot;"),
          clue = edit._2
        )
        // It says its own chrome colour, and waits for no other host.
        assertEquals(
          """<meta name="theme-color"[^>]*content="([^"]*)"""".r
            .findAllMatchIn(edit._2)
            .map(_.group(1))
            .toSet,
          Set("#1e1e1e")
        )
        assert(!edit._2.contains("https://"), clue = edit._2)
      }
    }
  }

  test("the add-on's own pages are an admin's, and send a stranger to log in") {
    served("this is not valid pkl").use { case (ts, _) =>
      def status(as: Option[String]) = ts
        .run(Request[IO](Method.GET, uri"/d/admin/edit"), as = as)
        .map(_.status)
      for {
        guest <- ts.auth.sessionFor(TestAuth.guest)
        _ <- assertIO(status(None), Status.SeeOther)
        _ <- assertIO(status(Some(guest)), Status.Forbidden)
        _ <- assertIO(status(Some(ts.auth.defaultSession)), Status.Ok)
      } yield ()
    }
  }

  test("a site.pkl that is really a dashboard says what it should be") {
    // Rare after the `site.pkl` rename, but reachable by hand, and then the
    // diagnostic is the instructions, shown as the error page at `/`.
    staged(
      """amends "@fh-dashboard/entry.pkl"
        |import "@fh-dashboard/components.pkl" as c
        |card = c.title("hi")
        |""".stripMargin
    ).use { case (prepared, app) =>
      get(app, "/").map { case (status, body) =>
        assertEquals(status, Status.Ok)
        val message = prepared.failed.head._2
        assert(message.contains("is not a site"), clue = message)
        assert(message.contains("@fh-dashboard/site.pkl"), clue = message)
        assert(body.contains("failed to build"), clue = body)
      }
    }
  }

  test("a boot serves the last dump, and the home's own once HA has started") {
    val starting = FakeConfig(coreState = "STARTING")
    val fewer = HouseFixture.all.filterNot(_ == HouseFixture.kitchenLight)
    val site =
      """amends "@fh-dashboard/site.pkl"
         |import "@fh-dashboard/components.pkl" as c
         |import "@fh-home/dump.pkl" as dump
         |card = (c.column) { children { c.title(dump.entities.all.length.toString()) } }
         |""".stripMargin
    (for {
      tmp <- IO.blocking(os.temp.dir(prefix = "fh-last-dump")).toResource
      before <- IO.blocking {
        val _ =
          PklWorkspace.bootstrap(tmp, PklWorkspace.dumpOf(HouseFixture.all))
        os.write.over(tmp / Site.EntryFile, site)
        Pins.homeVersion(tmp)
      }.toResource
      booted <- TestServer.ofWorkspace(
        tmp,
        fewer,
        starting,
        Server.SessionWindows.default.copy(answer = 200.millis),
        refreshed = true
      )
    } yield (tmp, before, booted._1, booted._2)).use {
      case (tmp, before, ts, prepared) =>
        val pin = IO.blocking(Pins.homeVersion(tmp))
        for {
          _ <- pin.map(assertEquals(_, before))
          _ = assertEquals(prepared.failed, Nil)
          _ = assert(prepared.fromLastDump)
          asked <- ts.run(
            Request[IO](
              Method.POST,
              uri"/system/dump/refresh"
            )
          )
          answer <- asked.as[String]
          _ = assertEquals(answer, """{"status":"waiting"}""")
          _ <- pin.map(assertEquals(_, before))
          _ <- ts.fake.coreState.set("RUNNING")
          moved <- pin
            .delayBy(100.millis)
            .iterateUntil(_ != before)
            .timeout(20.seconds)
        } yield assert(moved.isDefined, clue = moved)
    }
  }

  test("the refresh after a boot is tried on each connection until one works") {
    for {
      log <- Logging.console.create
      healthy <- SignallingRef[IO].of(true)
      tries <- SignallingRef[IO].of(0)
      refresh = tries
        .updateAndGet(_ + 1)
        .flatMap(n => IO.raiseError(Exception("dropped")).whenA(n == 1))
      reached = (n: Int) =>
        tries.discrete.find(_ >= n).compile.drain.timeout(10.seconds)
      running <- ServerApp.refreshOnceConnected(healthy, refresh, log).start
      _ <- reached(1)
      _ <- healthy.set(false) *> IO.sleep(50.millis) *> healthy.set(true)
      _ <- running.joinWithNever.timeout(10.seconds)
      n <- tries.get
    } yield assertEquals(n, 2)
  }

  private def allFailed: Resource[IO, (ServerApp.Prepared, HttpApp[IO])] =
    staged("this is not valid pkl")

  private def staged(
      entrypoint: String
  ): Resource[IO, (ServerApp.Prepared, HttpApp[IO])] =
    served(entrypoint).map((ts, prepared) => (prepared, ts.gatedApp))

  private def served(
      entrypoint: String
  ): Resource[IO, (TestServer, ServerApp.Prepared)] =
    for {
      tmp <- IO.blocking(os.temp.dir(prefix = "fh-all-failed")).toResource
      _ <- IO.blocking {
        val _ = PklWorkspace.bootstrap(tmp)
        os.write.over(tmp / Site.EntryFile, entrypoint)
      }.toResource
      booted <- TestServer.ofWorkspace(tmp)
    } yield booted

  private def get(app: HttpApp[IO], path: String): IO[(Status, String)] =
    app
      .run(Request[IO](Method.GET, Uri.unsafeFromString(path)))
      .flatMap(resp =>
        resp.body
          .through(fs2.text.utf8.decode)
          .compile
          .string
          .map(resp.status -> _)
      )

  private def htmlEscape(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  test(
    "the editor's language server is pkls, unless the setting names the other"
  ) {
    def first(preferred: Option[String], pkls: Option[String] = Some("/pkls")) =
      ServerApp
        .languageServers(pkls, Some("/pkl-lsp.jar"), preferred)
        .map(_.name)
    assertEquals(first(None), List("pkls", "pkl-lsp"))
    assertEquals(first(Some("pkl-lsp")), List("pkl-lsp", "pkls"))
    assertEquals(first(None, pkls = None), List("pkl-lsp"))
  }

  test("pkls is not handed Home Assistant's token") {
    val ws = os.temp.dir()
    LanguageServer.Pkls(ws / "pkls").launch(ws).map(_.process).map { env =>
      assert(!env.inheritEnv)
      assertEquals(
        env.extraEnv.keySet,
        Set("PATH", "XDG_CACHE_HOME", "FH_PKL_DESCRIBED")
      )
    }
  }

  test(
    "a page, a script, a refusal and a miss all carry the security headers"
  ) {
    TestServer
      .resource(Scene.empty.dashboard, Nil)
      .use { ts =>
        val script = fh.view.runtime.http.FrontendAssets.url("datastar")
        List(
          ts.pageResponse() -> Status.Ok,
          ts.get(Uri.unsafeFromString(s"/$script")) -> Status.Ok,
          ts.run(Request[IO](Method.GET, uri"/system/pkl/base.pkl"), None) ->
            Status.Unauthorized,
          ts.get(uri"/web/nothing.js") -> Status.NotFound
        ).traverse_ { (answer, status) =>
          answer.map { r =>
            assertEquals(r.status, status)
            def header(name: CIString) =
              r.headers.get(name).map(_.head.value)
            assertEquals(header(ci"X-Content-Type-Options"), Some("nosniff"))
            assertEquals(header(ci"Referrer-Policy"), Some("same-origin"))
          }
        }
      }
      .timeout(60.seconds)
  }
}
