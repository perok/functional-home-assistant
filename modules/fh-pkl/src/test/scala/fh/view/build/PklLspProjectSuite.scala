package fh.view.build

import org.pkl.core.project.Project

import java.nio.file.Files

/** The `pkl` a language server is given to run: one script for all the
  * workspaces of a cache.
  */
class PklLspProjectSuite extends munit.FunSuite {

  private val root = FunFixture[os.Path](
    _ => os.temp.dir(prefix = "fh-lsp-project"),
    os.remove.all(_)
  )

  private def workspace(root: os.Path, name: String): os.Path = {
    val dir = root / name
    os.write(
      dir / "PklProject",
      "amends \"pkl:Project\"\n",
      createFolders = true
    )
    os.write(
      dir / "PklProject.deps.json",
      """{"schemaVersion": 1, "resolvedDependencies": {}}"""
    )
    dir
  }

  root.test("the script is run, and left alone while it is right") { root =>
    val cache = root / "cache"
    val cli = PklLspProject.cli(cache)
    def refresh(dir: os.Path) = PklLspProject.refresh(
      dir,
      Project.loadFromPath((dir / "PklProject").toNIO),
      cache
    )
    // Which file it is: one that is run cannot be written.
    def file = Files.getAttribute(cli.toNIO, "unix:ino")

    val one = workspace(root, "one")
    refresh(one)
    val described = PklLspProject.described(one)
    val said = os
      .proc(cli, "eval")
      .call(env = Map(PklLspProject.DescribedEnv -> described.toString))
    assertEquals(said.out.text(), os.read(described))

    val first = file
    val _ = os.mtime.set(cli, 0)
    refresh(workspace(root, "two"))
    assertEquals(os.mtime(cli), 0L)

    val script = os.read(cli)
    os.write.over(cli, "another version's")
    refresh(workspace(root, "three"))
    assertEquals(os.read(cli), script)
    assertNotEquals(file, first)
    // Nothing else is left beside it.
    assertEquals(os.list(cli / os.up), Seq(cli))
  }
}
