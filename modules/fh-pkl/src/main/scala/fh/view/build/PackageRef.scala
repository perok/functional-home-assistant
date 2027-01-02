package fh.view.build

import cats.effect.IO
import io.circe.Json
import io.circe.parser.parse as parseJson

import java.util.zip.ZipFile
import scala.util.Using

/** `package://<Host>/<name>@<version>` and every string derived from it (ADR
  * 0010).
  */
case class PackageRef(name: String, version: String) {

  def uri: String = s"package://${PackageRef.Host}/$name@$version"

  /** Also the served artifact's file stem. */
  def base: String = s"$name@$version"

  def zipName: String = s"$base.zip"

  def jsonName: String = s"$base.json"

  def entryDir(cacheDir: os.Path): os.Path =
    PackageRef.entryDir(cacheDir, base)

  /** The text of its file `name`, where the cache has the package and that has
    * the file.
    */
  def text(cacheDir: os.Path, name: String): IO[Option[String]] =
    IO.blocking {
      val zip = entryDir(cacheDir) / zipName
      Option
        .when(os.exists(zip))(
          Using.resource(new ZipFile(zip.toIO))(z =>
            Option(z.getEntry(name))
              .map(e => new String(z.getInputStream(e).readAllBytes(), "UTF-8"))
          )
        )
        .flatten
    }
}

object PackageRef {

  /** RFC 2606 `.invalid`: `.local` is mDNS and real on an HA LAN. A laptop maps
    * it to its instance with one `http.rewrites` line.
    */
  val Host = "fh.invalid"

  private val UriRe =
    """package://[^/]+/([^@/]+)@([^@/]+)$""".r.unanchored

  def parse(uri: String): Option[PackageRef] =
    UriRe.findFirstMatchIn(uri).map(m => PackageRef(m.group(1), m.group(2)))

  /** The package called `name` that the workspace's lockfile resolves to, which
    * is the one its dashboards and a language server read.
    */
  def locked(dashboardsDir: os.Path, name: String): IO[Option[PackageRef]] = {
    val lockfile = dashboardsDir / "PklProject.deps.json"
    IO.blocking(Option.when(os.exists(lockfile))(os.read(lockfile)))
      .map(
        _.flatMap(parseJson(_).toOption)
          .flatMap(
            _.hcursor.get[Map[String, Json]]("resolvedDependencies").toOption
          )
          .flatMap(
            _.values
              .flatMap(_.hcursor.get[String]("uri").toOption)
              .flatMap(parse)
              .find(_.name == name)
          )
      )
  }

  def contentVersion(baseVersion: String, hash: String): String =
    s"$baseVersion-g${hash.take(12)}"

  // `package-2` is pkl's cache-format tag.
  def entryDir(cacheDir: os.Path, base: String): os.Path =
    cacheDir / "package-2" / Host / base
}
