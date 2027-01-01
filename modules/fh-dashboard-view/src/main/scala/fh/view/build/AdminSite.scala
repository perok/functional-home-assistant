package fh.view.build

import fh.view.model.{PagePath, SitePaths}
import io.circe.Json

/** The site the add-on brings, `dashboards/admin_site.pkl`, as its wire JSON:
  * evaluated by the build (`build.sbt`), since it reads no home and an
  * evaluation is seconds on a Pi. It stands beside the workspace's, under a key
  * that one cannot use.
  *
  * Read once at class-init, so a jar without it does not start.
  */
object AdminSite {

  private val File = "admin_site.json"

  val json: Json = orStop(
    io.circe.parser
      .parse(os.read(os.resource(using getClass.getClassLoader.nn) / File))
      .left
      .map(_.getMessage)
  )

  private val paths: SitePaths = orStop(Site.pathsIn(json, beside = Nil))

  /** Every address in it. */
  val pages: List[PagePath] =
    paths.all.map(_._1).filter(_ != PagePath.default)

  /** The editor's, which is what it opens on. */
  val editor: PagePath =
    paths.at(PagePath.default).fold(PagePath.default)(_.path)

  private def orStop[A](read: Either[String, A]): A =
    read.fold(why => sys.error(s"bundled $File: $why"), identity)
}
