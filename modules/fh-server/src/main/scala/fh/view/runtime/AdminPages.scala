package fh.view.runtime

import cats.data.{Kleisli, OptionT}
import cats.effect.IO
import fh.view.FHError
import fh.view.build.{AdminSite, Minifier, Site}
import fh.view.model.PagePath
import fh.view.runtime.session.{LiveSite, PageWire}
import org.http4s.*
import org.typelevel.log4cats.Logger

/** The add-on's own pages: a site beside the workspace's, under its addresses,
  * served whatever that one is (ADR 0037). A page of it has all the requests of
  * a page, so which site one is for is told by what it names: a path, a file or
  * the page that asks.
  *
  * @param loaded
  *   puts the site in what `served` serves. Awaited by a stream too, since a
  *   page open across a restart asks for that first.
  * @param has
  *   whether a page of the site goes by this `conn`
  */
private[runtime] final class AdminPages(
    pages: List[PagePath],
    loaded: IO[Unit],
    served: HttpRoutes[IO],
    links: String => IO[Boolean],
    has: String => IO[Boolean]
) {

  private val keys = pages.flatMap(_.keys.headOption).toSet

  /** These, before `own`, the workspace's. */
  def routes(own: HttpRoutes[IO]): HttpRoutes[IO] = Kleisli { req =>
    def to(its: Boolean, req: Request[IO]) = (if (its) served else own) (req)
    def page = OptionT.liftF(loaded).flatMap(_ => served(req))
    req.uri.path.segments.map(_.decoded()).toList match {
      case "d" :: key :: _ if keys(key) => page
      case "sse" :: "dashboard" :: key :: rest
          if keys(key) && rest.lastOption.contains("patch") =>
        page
      case List("assets", name) =>
        OptionT.liftF(links(name)).flatMap(to(_, req))
      case "sse" :: _ if req.method == Method.POST =>
        OptionT.liftF(AdminPages.read(req)).flatMap { read =>
          OptionT
            .liftF(
              read.bodyText.compile.string
                .flatMap(PageWire.connIn(_).fold(IO.pure(false))(has))
            )
            .flatMap(to(_, read))
        }
      case _ => own(req)
    }
  }
}

private[runtime] object AdminPages {

  /** Far over what a page posts, which is at most an author's unsaved files.
    * Read before anyone is asked who they are, and a Pi has little memory.
    */
  private val MostPosted = 4L * 1024 * 1024

  private def read(req: Request[IO]): IO[Request[IO]] =
    req.toStrict(Some(MostPosted)).adaptError {
      case _: Message.EntityStreamException =>
        FHError(413, "that is more than a page posts")
    }

  /** At the first request and not at boot, which few need it after. */
  def load(into: LiveSite, minifier: Minifier, log: Logger[IO]): IO[Unit] =
    for {
      site <- Site.decode(
        AdminSite.json,
        log = log,
        minifier = minifier,
        beside = Nil,
        providers = ShippedProviders.all
      )
      _ <- into.settle(site.defaults, minifier)
      _ <- into.applySite(site.islands, site.paths, Map.empty, Map.empty)
    } yield ()
}
