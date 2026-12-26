package fh.view.smoke

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.{Port, port}
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.options.{ServiceWorkerPolicy, WaitUntilState}
import com.microsoft.playwright.{Browser, BrowserContext, Page}
import fh.view.runtime.TestServer
import fh.view.testkit.HouseFixture
import org.http4s.dsl.io.*
import org.http4s.headers.Location
import org.http4s.implicits.*
import org.http4s.{HttpApp, Request, Response}

import scala.concurrent.duration.*

/** The last copy of a page, shown while the server cannot be reached (ADR
  * 0014). The one suite with a service worker: [[SmokeSuite]] blocks it.
  *
  * The server is really gone: its port is closed and opened again. The app
  * behind it lives on, so a state changed meanwhile is what the page must show
  * once back.
  */
class OfflineSmokeSuite extends SmokeSuite {

  private def entry(body: String) =
    s"""amends "@fh-dashboard/entry.pkl"
       |
       |import "@fh-dashboard/components.pkl" as c
       |import "@fh-home/dump.pkl" as dump
       |
       |access = c.access.public
       |card = (c.column) {
       |  children {
       |$body
       |  }
       |}
       |""".stripMargin

  private val light =
    s"dump.entities.${HouseFixture.kitchenLight.dumpKey}"

  private val home = entry(
    s"""    c.title("Home page")
       |    c.button("Away", c.view.navigate("away"))
       |    c.button("Light", c.tap.toggle($light)).secondary(c.exprOf($light, "'is ' + value.state"))""".stripMargin
  )

  private val away = entry(
    """    c.title("Away page")
      |    c.button("Home", c.view.navigate("home"))""".stripMargin
  )

  /** A server that can be stopped, on the port it keeps. */
  private final class Site(
      val ts: TestServer,
      at: Port,
      running: Ref[IO, Option[IO[Unit]]],
      through: Ref[IO, HttpApp[IO] => HttpApp[IO]]
  ) {
    val url: String = s"http://127.0.0.1:$at"

    def stop: IO[Unit] = running.getAndSet(None).flatMap(_.sequence_)

    def start: IO[Unit] =
      Site.listen(ts.gatedApp, at, through).allocated.flatMap { case (_, off) =>
        running.set(Some(off))
      }

    /** What stands between the browser and the app from here on. */
    def behind(f: HttpApp[IO] => HttpApp[IO]): IO[Unit] = through.set(f)
  }

  private object Site {
    def listen(
        app: HttpApp[IO],
        at: Port,
        through: Ref[IO, HttpApp[IO] => HttpApp[IO]]
    ): Resource[IO, Port] =
      TestServer.listen(
        HttpApp[IO](req => through.get.flatMap(_(app).run(req))),
        at
      )
  }

  private val site: Resource[IO, Site] =
    for {
      served <- TestServer.servedWorkspace(
        "home",
        home,
        List(HouseFixture.kitchenLight),
        others = List("away" -> away)
      )
      through <- Ref[IO].of(identity[HttpApp[IO]]).toResource
      running <- Resource.make(Ref[IO].of(Option.empty[IO[Unit]]))(
        _.get.flatMap(_.sequence_)
      )
      first <- Site
        .listen(served._1.gatedApp, port"0", through)
        .allocated
        .toResource
      _ <- running.set(Some(first._2)).toResource
    } yield Site(served._1, first._1, running, through)

  private def context: Resource[IO, BrowserContext] =
    Resource.make(
      IO.blocking(
        browser.newContext(
          new Browser.NewContextOptions()
            .setServiceWorkers(ServiceWorkerPolicy.ALLOW)
        )
      )
    )(c => IO.blocking(c.close()))

  private def onSite(f: (Site, BrowserContext) => IO[Unit]): IO[Unit] =
    (site, context).tupled.use(f.tupled).timeout(90.seconds)

  private def open(ctx: BrowserContext, url: String): IO[Page] =
    IO.blocking(ctx.newPage()).flatTap(go(_, url))

  private def go(page: Page, url: String): IO[Unit] =
    IO.blocking {
      val _ = page.navigate(
        url,
        new Page.NavigateOptions()
          .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
      )
    }

  private def shows(page: Page, text: String): IO[Unit] =
    IO.blocking(assertThat(page.getByText(text)).isVisible())

  private def gone(page: Page, text: String): IO[Unit] =
    IO.blocking(assertThat(page.getByText(text)).isHidden())

  private val Offline = "Reconnecting to the dashboard"

  private def copies(page: Page): IO[List[String]] =
    IO.blocking(
      BrowserSuite.asJsStrings(
        page.evaluate(
          """async () => (await (await caches.open("fh-pages")).keys())
            |  .map(r => new URL(r.url).pathname)""".stripMargin
        )
      )
    )

  private def stored(page: Page, path: String): IO[Unit] =
    eventually(copies(page))(_.contains(path)).void

  private def controlled(page: Page): IO[Unit] =
    IO.blocking {
      val _ =
        page.waitForFunction("() => !!navigator.serviceWorker.controller")
    }

  /** A page whose worker runs and holds it, from a second load. */
  private def ready(site: Site, ctx: BrowserContext, path: String): IO[Page] =
    for {
      page <- open(ctx, s"${site.url}$path")
      _ <- controlled(page)
      _ <- go(page, s"${site.url}$path")
      _ <- stored(page, path)
    } yield page

  private def conn(page: Page): IO[String] =
    IO.blocking(
      page.evaluate("() => sessionStorage.getItem('fh.conn')").toString
    )

  private def hide(page: Page): IO[Unit] =
    IO.blocking {
      val _ = page.evaluate(
        """() => { Object.defineProperty(document, "hidden", { value: true, configurable: true });
          |  document.dispatchEvent(new Event("visibilitychange"));
          |  delete document.hidden }""".stripMargin
      )
    }

  private def light(site: Site, state: String): IO[Unit] =
    site.ts.record(HouseFixture.kitchenLight.copy(state = state))

  test("a copy and its age, then live values without a reload") {
    onSite { (site, ctx) =>
      for {
        _ <- light(site, "off")
        page <- ready(site, ctx, "/d/home")
        _ <- shows(page, "is off")
        _ <- site.stop
        _ <- light(site, "on")
        _ <- go(page, s"${site.url}/d/home")
        _ <- shows(page, "is off")
        _ <- shows(page, Offline)
        _ <- IO.blocking(
          assertThat(page.locator(".fh-offline-sse"))
            .containsText(java.util.regex.Pattern.compile("Showing .*\\d\\d"))
        )
        _ <- site.start
        _ <- shows(page, "is on")
        _ <- gone(page, Offline)
      } yield ()
    }
  }

  test("a page never stored: the last one stored, under its own address") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- site.stop
        _ <- go(page, s"${site.url}/d/away")
        _ <- shows(page, "Home page")
        _ <- IO.blocking(assertEquals(page.url(), s"${site.url}/d/home"))
        _ <- site.start
        _ <- gone(page, Offline)
        // The redirect is not remembered.
        _ <- go(page, s"${site.url}/d/away")
        _ <- shows(page, "Away page")
        _ <- IO.blocking(assertEquals(page.url(), s"${site.url}/d/away"))
      } yield ()
    }
  }

  test("the same page with another query: the copy's own address") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/away")
        _ <- ready(site, ctx, "/d/home")
        _ <- site.stop
        _ <- go(page, s"${site.url}/d/away?v.x=1")
        _ <- shows(page, "Away page")
        _ <- IO.blocking(assertEquals(page.url(), s"${site.url}/d/away"))
      } yield ()
    }
  }

  test("a page reached only through a link is stored") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- conn(page).flatMap(site.ts.awaitPageStream)
        _ <- IO.blocking {
          val _ = page.evaluate("() => { window.__same = true }")
          page.getByText("Away").click()
        }
        _ <- shows(page, "Away page")
        _ <- IO.blocking(
          assertEquals(page.evaluate("() => window.__same"), true: Any)
        )
        _ <- stored(page, "/d/away")
        _ <- site.stop
        _ <- go(page, s"${site.url}/d/away")
        _ <- shows(page, "Away page")
      } yield ()
    }
  }

  test("the first visit ever is stored when the page is hidden") {
    onSite { (site, ctx) =>
      for {
        page <- open(ctx, s"${site.url}/d/home")
        _ <- controlled(page)
        before <- copies(page)
        _ = assertEquals(before, Nil)
        _ <- hide(page)
        _ <- stored(page, "/d/home")
      } yield ()
    }
  }

  test("a copy taken after an edit has its files, which no page asked for") {
    onSite { (site, ctx) =>
      for {
        page <- open(ctx, s"${site.url}/d/home")
        _ <- controlled(page)
        // An island the open page does not show, so it is sent nothing.
        _ <- site.ts.restyle("away")(_ + "\nbody{outline:3px solid red}")
        _ <- hide(page)
        _ <- stored(page, "/d/home")
        _ <- eventually(
          IO.blocking(
            BrowserSuite.asJsStrings(
              page.evaluate(
                """async () => {
                  |  const html = await (await (await caches.open("fh-pages")).match(location.href)).text();
                  |  const named = html.match(/assets\/site-[^"]+/g);
                  |  const files = await caches.open("fh-static");
                  |  const kept = await Promise.all(named.map(f => files.match(new URL(f, document.baseURI))));
                  |  return kept.map(r => r ? "kept" : "missing") }""".stripMargin
              )
            )
          )
        )(_ == List("kept", "kept"))
        _ <- site.stop
        _ <- go(page, s"${site.url}/d/home")
        _ <- shows(page, Offline)
        _ <- IO.blocking(
          assertThat(page.locator("body")).hasCSS("outline-width", "3px")
        )
      } yield ()
    }
  }

  test("two pages on one copy have a session each") {
    onSite { (site, ctx) =>
      for {
        one <- ready(site, ctx, "/d/home")
        live <- conn(one)
        _ <- site.stop
        two <- open(ctx, s"${site.url}/d/home")
        three <- open(ctx, s"${site.url}/d/home")
        conns <- List(two, three).traverse(conn)
        _ = assertEquals((live :: conns).distinct.size, 3, clue = conns)
        _ <- site.start
        _ <- List(one, two, three).traverse_(gone(_, Offline))
        _ <- conns.traverse_(site.ts.awaitPageStream)
      } yield ()
    }
  }

  test(
    "a proxy with nothing behind it is no server; our own 503 is an answer"
  ) {
    onSite { (site, ctx) =>
      def answering(status: org.http4s.Status) =
        site.behind(_ =>
          HttpApp.pure[IO](Response[IO](status).withEntity("proxy says no"))
        )
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- answering(BadGateway)
        _ <- go(page, s"${site.url}/d/home")
        _ <- shows(page, "Home page")
        _ <- answering(ServiceUnavailable)
        _ <- go(page, s"${site.url}/d/home")
        _ <- shows(page, "proxy says no")
      } yield ()
    }
  }

  /** Page loads wait `d`; the rest goes through. */
  private def slowLoads(d: FiniteDuration)(app: HttpApp[IO]): HttpApp[IO] =
    HttpApp[IO] { req =>
      IO.sleep(d).whenA(isLoad(req)) *> app.run(req)
    }

  private def isLoad(req: Request[IO]) =
    req.headers.headers
      .exists(h =>
        h.name.toString.equalsIgnoreCase("Sec-Fetch-Mode") &&
          h.value == "navigate"
      )

  test("a silent server: the copy after three seconds, live at once after") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- light(site, "off")
        _ <- site.behind(slowLoads(20.seconds))
        took <- go(page, s"${site.url}/d/home").timed.map(_._1)
        _ = assert(took > 2.seconds && took < 10.seconds, clue = took)
        _ <- shows(page, "is off")
        _ <- gone(page, Offline)
      } yield ()
    }
  }

  test("a silent server and a page never stored: three seconds, not twice") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- site.behind(slowLoads(20.seconds))
        took <- go(page, s"${site.url}/d/away").timed.map(_._1)
        _ = assert(took > 2.seconds && took < 5500.millis, clue = took)
        _ <- IO.blocking(assertEquals(page.url(), s"${site.url}/d/home"))
      } yield ()
    }
  }

  test("the banner stays while nothing answers at all") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- site.behind(_ => HttpApp[IO](_ => IO.never))
        _ <- go(page, s"${site.url}/d/home")
        _ <- shows(page, "Home page")
        // Past the banner's own 600 ms debounce, which `started` runs through.
        _ <- IO.sleep(1500.millis)
        _ <- shows(page, Offline)
      } yield ()
    }
  }

  test("a load the server ordered waits for the server, so it cannot loop") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        loads <- Ref[IO].of(0)
        _ <- site.behind(app =>
          HttpApp[IO](req =>
            loads.update(_ + 1).whenA(isLoad(req)) *>
              slowLoads(5.seconds)(app).run(req)
          )
        )
        before <- conn(page)
        _ <- IO.blocking(page.evaluate("() => window.fhReload(true)")).attempt
        _ <- eventually(conn(page).attempt)(_.exists(_ != before))
        // As the server writes it; a copy has its age there.
        html <- IO.blocking(page.content())
        _ = assert(
          html.contains("_sse: 0, _storedAt: ''"),
          clue = "the copy was shown"
        )
        n <- loads.get
        _ = assertEquals(n, 1)
      } yield ()
    }
  }

  test("a load that ends at the login leaves no copy") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- site.behind(app =>
          HttpApp[IO](req =>
            if (req.uri.path.renderString == "/d/home")
              SeeOther(Location(uri"/auth/login"))
            else if (req.uri.path.renderString == "/auth/login")
              Ok("the login")
            else app.run(req)
          )
        )
        _ <- go(page, s"${site.url}/d/home")
        _ <- shows(page, "the login")
        _ <- eventually(copies(page))(_.isEmpty)
      } yield ()
    }
  }

  test("logging out leaves no copy") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        _ <- IO.blocking(
          page.evaluate(
            """() => fetch("/auth/logout", { method: "POST", redirect: "manual" }).then(() => 0)"""
          )
        )
        _ <- eventually(copies(page))(_.isEmpty)
      } yield ()
    }
  }

  test("a page asked for before the logout is not stored after it") {
    onSite { (site, ctx) =>
      for {
        page <- ready(site, ctx, "/d/home")
        other <- open(ctx, s"${site.url}/d/home")
        asked <- Deferred[IO, Unit]
        answer <- Deferred[IO, Unit]
        _ <- site.behind(app =>
          HttpApp[IO](req =>
            (asked.complete(()) *> answer.get).whenA(isLoad(req)) *>
              app.run(req)
          )
        )
        load <- go(other, s"${site.url}/d/away").start
        _ <- asked.get
        _ <- IO.blocking(
          page.evaluate(
            """() => fetch("/auth/logout", { method: "POST", redirect: "manual" }).then(() => 0)"""
          )
        )
        _ <- answer.complete(())
        _ <- load.joinWithNever
        _ <- shows(other, "Away page")
        // Nothing says that a store did NOT happen.
        _ <- IO.sleep(1.second)
        left <- copies(page)
        // Home is: the page left asked for it anew, and this server has no
        // login to refuse it.
        _ = assert(!left.contains("/d/away"), clue = left)
      } yield ()
    }
  }
}
