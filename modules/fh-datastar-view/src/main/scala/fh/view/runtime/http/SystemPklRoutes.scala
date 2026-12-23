package fh.view.runtime.http

import cats.effect.IO
import fh.view.build.{AddonBootstrap, LibPackage, SystemPkl}
import fh.view.FHError
import fh.view.auth.{AuthGate, Requirement}
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.headers.{
  `Cache-Control`,
  `Content-Type`,
  `If-None-Match`,
  ETag
}

import java.nio.charset.StandardCharsets.UTF_8

/** `/system/pkl` serves pkl-lsp, the editor and `fh` on a laptop; the server's
  * own eval resolves offline from the seeded cache. Admin only: the dump names
  * the whole house and its users (ADR 0023).
  */
private[runtime] final class SystemPklRoutes(
    gate: AuthGate,
    systemPkl: SystemPkl
) {

  val routes: HttpRoutes[IO] = AuthGate.require(gate, Requirement.Admin) {
    // Before `:name`, which would match it as `name = "packages"`.
    case GET -> Root / "system" / "pkl" / "packages" =>
      FHError.answered(
        systemPkl.packagesIndex.flatMap(json =>
          Ok(json).map(
            _.putHeaders(`Content-Type`(MediaType.application.json))
          )
        )
      )

    // The machine-agnostic scaffold `fh init` writes verbatim (ADR 0010);
    // `.fh/machine.json` is per machine and not served. Before `:name`.
    case GET -> Root / "system" / "pkl" / "base.pkl" =>
      Ok(AddonBootstrap.BaseManifest)
        .map(_.putHeaders(`Content-Type`(MediaType.text.plain)))
    case GET -> Root / "system" / "pkl" / "PklProject" =>
      Ok(AddonBootstrap.ConsumerManifest)
        .map(_.putHeaders(`Content-Type`(MediaType.text.plain)))
    case GET -> Root / "system" / "pkl" / "gitignore" =>
      Ok(AddonBootstrap.GitignoreTemplate)
        .map(_.putHeaders(`Content-Type`(MediaType.text.plain)))

    case req @ GET -> Root / "system" / "pkl" / name =>
      FHError.answered(
        systemPkl.module(name).flatMap(systemPklResponse(_, req))
      )

    // pkl's remote-package protocol, so a laptop resolves the instance's own
    // sha256-pinned packages with one `http.rewrites` line (ADR 0010). No cache
    // headers: a proxy-cached zip turns a dev image's changed lib bytes under
    // an unchanged version into a stale-checksum failure.
    case GET -> Root / "system" / "pkl" / "packages" / file =>
      FHError.answered(systemPkl.packageArtifact(file).flatMap { bytes =>
        val mediaType =
          if (file.endsWith(".zip")) MediaType.application.zip
          else MediaType.application.json
        Ok(bytes).map(_.putHeaders(`Content-Type`(mediaType)))
      })
  }

  /** `no-cache` is the load-bearing header: `dump.pkl` changes under a fixed
    * URL, and a stored copy would offer completions for devices that are gone.
    * The ETag serves browser/editor JS; pkl-core 0.32.1 does no conditional
    * requests at all.
    */
  private def systemPklResponse(
      text: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val etag = EntityTag(LibPackage.sha256(text.getBytes(UTF_8)))
    val fresh = req.headers
      .get[`If-None-Match`]
      .exists {
        case `If-None-Match`(None)       => true
        case `If-None-Match`(Some(tags)) =>
          tags.exists(t => t.tag == etag.tag)
      }
    val cacheControl = `Cache-Control`(CacheDirective.`no-cache`())
    if (fresh) NotModified().map(_.putHeaders(ETag(etag), cacheControl))
    else
      Ok(text).map(
        _.withContentType(`Content-Type`(MediaType.text.plain))
          .putHeaders(ETag(etag), cacheControl)
      )
  }
}
