import java.net.URI
import java.nio.file.{Files, StandardCopyOption}
import java.security.MessageDigest
import sbt.*
import scala.sys.process.*

/** pkls, the language server behind the editor (ADR 0010): one native binary
  * per platform from its GitHub release, checked against the sums here.
  * `pkls-update.sh` takes a newer one, which the workflow of that name runs.
  */
object Pkls {

  private val Version = "0.2.4"

  /** By the name a binary is staged under, which for Linux is what Docker calls
    * the platform (`TARGETARCH`).
    */
  private val Releases = Map(
    "amd64" -> (
      "x86_64-unknown-linux-musl",
      "77cac1b11d8c2e0dd56746d925fe3eeccfb3d74c07e3611b2675842c88732edd"
    ),
    "arm64" -> (
      "aarch64-unknown-linux-musl",
      "b4c0f0e45ff04e2b041d47830227a1790c289d443f7941aa20f292fc5c4e4770"
    ),
    "mac-amd64" -> (
      "x86_64-apple-darwin",
      "277f182ac4ebb5549833f49b84504606340c1f40aa1cad4346876c35a1377427"
    ),
    "mac-arm64" -> (
      "aarch64-apple-darwin",
      "89f281eb07632417099d70a976843b547d2af5b936570624ad46ec85cc42f2d6"
    )
  )

  val Image: Seq[String] = Seq("amd64", "arm64")

  def host: String = {
    val arch =
      if (Set("aarch64", "arm64")(sys.props("os.arch"))) "arm64" else "amd64"
    if (sys.props("os.name").startsWith("Mac")) s"mac-$arch" else arch
  }

  def stage(platform: String, dir: File, log: sbt.util.Logger): File = {
    val (target, sum) = Releases(platform)
    val binary = dir / s"pkls-$platform"
    val stamp = dir / s"pkls-$platform.source"
    if (!binary.exists || !stamp.exists || IO.read(stamp) != sum)
      IO.withTemporaryDirectory { tmp =>
        val archive = tmp / "pkls.tar.gz"
        val url =
          s"https://github.com/radiosilence/pkls/releases/download/v$Version/pkls-$target.tar.gz"
        val in = URI.create(url).toURL.openStream()
        try Files.copy(in, archive.toPath)
        finally in.close()
        val got = MessageDigest
          .getInstance("SHA-256")
          .digest(IO.readBytes(archive))
          .map("%02x".format(_))
          .mkString
        if (got != sum) sys.error(s"$url is not what was pinned: $got")
        val code =
          Process(Seq("tar", "xzf", archive.getPath, "-C", tmp.getPath)).!
        if (code != 0) sys.error(s"tar could not unpack $url")
        IO.createDirectory(dir)
        Files.move(
          (tmp / "pkls").toPath,
          binary.toPath,
          StandardCopyOption.REPLACE_EXISTING
        )
        IO.write(stamp, sum)
        log.info(s"staged pkls $Version ($target) -> $binary")
      }
    binary
  }
}
