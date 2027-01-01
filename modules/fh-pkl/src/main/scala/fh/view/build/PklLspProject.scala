package fh.view.build

import io.circe.Json
import io.circe.parser.parse
import org.pkl.core.project.Project

import scala.jdk.CollectionConverters.*

/** What a language server would learn of the project from the `pkl` CLI, which
  * the add-on does not ship, from what pkl-core has already resolved: the
  * declared dependencies, the lockfile, the cache.
  *
  * pkls runs the CLI and gets [[cli]], which prints [[described]]. pkl-lsp
  * reads the state its own sync leaves, `.pkl-lsp/projects.json`, in its own
  * format (`myType`, `package://` where the lockfile says `projectpackage://`).
  * `PklEditorSupportSuite` fails when a bump of either moves what it asks.
  */
private[view] object PklLspProject {

  /** Where [[cli]] finds [[described]], which is the workspace's while the
    * script is the cache's.
    */
  val DescribedEnv = "FH_PKL_DESCRIBED"

  def described(dashboardsDir: os.Path): os.Path =
    dashboardsDir / ".pkl-lsp" / "described.json"

  /** Stands in for `pkl`: `eval` prints the project, and `project resolve` and
    * `download-package` have nothing left to do. In the cache, since a
    * workspace may be on a share that runs nothing.
    */
  def cli(cache: os.Path): os.Path = cacheHome(cache) / "bin" / "pkl"

  /** After the lockfile, whenever it is newer. Editor state only: a failure
    * here never fails the build it rides on.
    */
  def refresh(
      dashboardsDir: os.Path,
      project: Project,
      cache: os.Path
  ): Unit = {
    val lockfile = dashboardsDir / "PklProject.deps.json"
    val state = dashboardsDir / ".pkl-lsp" / "projects.json"
    if (
      os.exists(lockfile) &&
      (!List(state, described(dashboardsDir), cli(cache)).forall(os.exists) ||
        os.mtime(lockfile) > os.mtime(state))
    ) {
      val _ = scala.util.Try {
        write(dashboardsDir, project, cache)
        linkCache(cache)
        writeCli(cache)
      }
    }
  }

  /** What to hand a language server as `XDG_CACHE_HOME`. Both find packages
    * only under `$XDG_CACHE_HOME/pkl`, never through the project's
    * `moduleCacheDir`, and the add-on's cache is `/data/pkl-cache`: this
    * directory's `pkl` links to it. Beside the cache, not in the workspace,
    * since they keep their own files under it too.
    */
  def cacheHome(cache: os.Path): os.Path = cache / os.up / "pkl-lsp-xdg"

  private def linkCache(cache: os.Path): Unit = {
    val link = cacheHome(cache) / "pkl"
    if (!os.isLink(link) || os.readLink.absolute(link) != cache) {
      os.makeDir.all(link / os.up)
      val _ = os.remove(link)
      os.symlink(link, cache)
    }
  }

  /** Never written in place, nor for nothing: a file open for writing cannot be
    * run, and another workspace's language server may be running it.
    */
  private def writeCli(cache: os.Path): Unit = {
    val script =
      s"""#!/bin/sh
         |[ "$$1" != eval ] || cat "$$$DescribedEnv"
         |""".stripMargin
    val at = cli(cache)
    if (!os.exists(at) || os.read(at) != script) {
      os.makeDir.all(at / os.up)
      val next = os.temp(
        script,
        dir = at / os.up,
        perms = "rwxr-xr-x",
        deleteOnExit = false
      )
      os.move(next, at, replaceExisting = true, atomicMove = true)
    }
  }

  private def write(
      dashboardsDir: os.Path,
      project: Project,
      cache: os.Path
  ): Unit = {
    val lockfile = dashboardsDir / "PklProject.deps.json"
    val resolved = parse(os.read(lockfile)).toOption
      .flatMap(_.hcursor.downField("resolvedDependencies").focus)
      .getOrElse(Json.obj())
      .mapObject(_.mapValues(_.mapObject { dep =>
        // kotlinx reads the discriminator only as the first key.
        val rest = dep.remove("type").toList.map {
          case ("uri", u) =>
            "uri" -> u.asString
              .fold(u)(s => Json.fromString(s.stripPrefix("project")))
          case kv => kv
        }
        io.circe.JsonObject.fromIterable(
          dep("type").map("myType" -> _).toList ++ rest
        )
      }))
    val declared = project.getDependencies.remoteDependencies.asScala.toList
      .sortBy(_._1)
      .map((name, dep) => name -> Json.fromString(dep.getPackageUri.toString))
    val description = Json.obj(
      "file" -> Json.fromString(
        (dashboardsDir / "PklProject").toNIO.toUri.toString
      ),
      "packageName" -> Json.Null,
      "packageUri" -> Json.Null,
      "declaredDependencies" -> Json.obj(declared*),
      "evaluatorSettings" -> Json.Null
    )
    val state = Json.obj(
      "schemaVersion" -> Json.fromInt(1),
      "pklProjects" -> Json.arr(
        Json.obj(
          "projectFile" -> Json.fromString("PklProject"),
          "packageName" -> Json.Null,
          "packageUri" -> Json.Null,
          "declaredDependencies" -> Json.obj(declared*),
          "resolvedDependencies" -> resolved,
          "evaluatorSettings" -> Json.obj(
            "moduleCacheDir" -> Json.fromString(cache.toString)
          )
        )
      )
    )
    val dir = dashboardsDir / ".pkl-lsp"
    os.write.over(
      described(dashboardsDir),
      description.spaces2,
      createFolders = true
    )
    os.write.over(dir / "projects.json", state.spaces2)
    // As pkl-lsp's own sync leaves it: the state is per machine.
    os.write.over(dir / ".gitignore", "*\n")
  }
}
