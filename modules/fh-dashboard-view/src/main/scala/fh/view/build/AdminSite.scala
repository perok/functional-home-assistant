package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.{PagePath, SitePaths}
import io.circe.Json

/** The site the add-on brings, `dashboards/admin_site.pkl`, as its wire JSON:
  * evaluated by the build (`build.sbt`), since it reads no home and an
  * evaluation is seconds on a Pi. It stands beside the workspace's, under a key
  * that one cannot use.
  */
object AdminSite {

  def json: IO[Json] = IO.blocking(read).flatMap(_.liftTo[IO])

  private def read: Either[Throwable, Json] =
    io.circe.parser.parse(
      os.read(os.resource(using getClass.getClassLoader.nn) / "admin_site.json")
    )

  private lazy val paths: SitePaths =
    read
      .flatMap(
        Site.pathsIn(_, beside = Nil).leftMap(IllegalStateException(_))
      )
      .fold(throw _, identity)

  /** Every address in it. */
  lazy val pages: List[PagePath] =
    paths.all.map(_._1).filter(_ != PagePath.default)

  /** The editor's, which is what it opens on. */
  lazy val editor: PagePath =
    paths.at(PagePath.default).fold(PagePath.default)(_.path)
}
