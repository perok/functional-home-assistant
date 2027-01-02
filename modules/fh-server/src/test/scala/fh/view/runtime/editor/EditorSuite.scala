package fh.view.runtime.editor

import fh.view.runtime.http.FrontendAssets
import fh.view.testkit.TestAuth

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.jsonEncoder
import org.http4s.implicits.*

/** What the editor offers to edit, plus the bundle it boots from. The bundle is
  * a built, gitignored artifact, and when it is missing or not really bundled
  * the failure is total and silent: the module import throws, so neither the
  * file list nor the on-screen error handler ever exists, and the editor is
  * blank. A text check off the classpath, so it runs in the normal suite.
  *
  * A classic script picking up an `import` from a split chunk is not checked
  * here: `vite.config.ts`'s `fh-assert-self-contained` fails the build on it.
  */
class EditorSuite extends munit.FunSuite {

  /** Filenames carry a content hash, so nothing can spell one out. */
  private def bundle(entry: String): String = FrontendAssets.content(entry)

  test("the editor bundle is present and self-contained") {
    val app = bundle("app")

    // CodeMirror is inside it: the source is ~10KB and the bundle ~650KB.
    assert(app.length > 100000, clue = app.length)

    // A bare package specifier would throw on import in the browser (no import
    // map, no CDN): the blank-editor failure.
    val unbundled = "from\\s*[\"']([^./\"'][^\"']*)[\"']".r
      .findAllMatchIn(app)
      .map(_.group(1))
      .toList
    assertEquals(
      unbundled,
      Nil,
      clue =
        s"the editor imports unbundled modules: ${unbundled.mkString(", ")}"
    )
  }

  test("the page shell bundle defines the helpers the document calls") {
    val shell = bundle("shell")
    // The document calls all four: fhConn mid-body, fhScroll on its last line,
    // fhRegisterSw in the head, fhToast from the banner's signal-patch handler.
    List("fhToast", "fhConn", "fhScroll", "fhRegisterSw").foreach(fn =>
      assert(shell.contains(s"window.$fn="), clue = (fn, shell))
    )
  }

  test("a page's overlay has its stylesheet") {
    val overlay = bundle("overlay")
    assert(overlay.contains("#fh-edit-bar{"), clue = overlay)
  }

  test("only files the manifest names are served") {
    assert(
      FrontendAssets.serves(FrontendAssets.url("app").stripPrefix("web/"))
    )
    // An allowlist of built filenames, so a made-up name or traversal is no
    // route.
    assert(!FrontendAssets.serves("editor.js"))
    assert(!FrontendAssets.serves("../application.conf"))
  }

  /** The entrypoint, a module, the manifest, its lockfile, a machine-specific
    * `.fh/` and a `lib/` source.
    */
  private def workspace(f: os.Path => Unit): Unit = {
    val ws = os.temp.dir() / "ws"
    os.makeDir.all(ws / "lib")
    os.makeDir.all(ws / ".fh")
    os.write(ws / "site.pkl", "// the entrypoint")
    os.write(ws / "pkl-tabs.pkl", "// tabs")
    os.write(ws / "PklProject", "amends \"...\"")
    os.write(ws / "PklProject.deps.json", "{}")
    os.write(ws / ".fh" / "machine.json", "{}")
    os.write(ws / "lib" / "components.pkl", "// lib")
    f(ws)
  }

  private def routes(ws: os.Path) =
    new EditorRoutes(ws, TestAuth.openGate).routes

  private def text(ws: os.Path, file: String): Option[String] =
    EditorFiles(ws).text(List(file)).unsafeRunSync()

  test("the file list carries the sources, each with its kind") {
    workspace { ws =>
      val entries =
        EditorFiles(ws).list(None).unsafeRunSync().map(f => f.name -> f.kind)
      // Exactly one entrypoint; everything else is an ordinary source, dimmed
      // in the list (ADR 0021).
      assertEquals(
        entries,
        List(
          "pkl-tabs.pkl" -> "module",
          "site.pkl" -> "entry",
          "lib/components.pkl" -> "lib",
          "PklProject" -> "manifest"
        )
      )
      val names = entries.map(_._1)
      assert(!names.contains("PklProject.deps.json"), clue = names)
      assert(!names.exists(_.startsWith(".fh")), clue = names)
    }
  }

  test("a write says whether the site actually reads the file") {
    // Saving a file no dashboard reads is allowed, but silence would read as
    // "it is live". The answer is static analysis of the entrypoint, right as
    // soon as the file is on disk. An analysis that cannot run answers the
    // conservative superset (`PklBuild.fileImports`), so it is never wrong the
    // confident way.
    workspace { ws =>
      def put(name: String, body: String) = routes(ws).orNotFound
        .run(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/edit/file/$name"))
            .withEntity(body)
        )
        .flatMap(resp =>
          resp.body
            .through(fs2.text.utf8.decode)
            .compile
            .string
            .map(resp.status -> _)
        )
        .unsafeRunSync()

      val (entryStatus, entryBody) = put("site.pkl", "// the entrypoint")
      assertEquals(entryStatus, Status.Ok)
      assertEquals(
        parse(entryBody).toOption
          .flatMap(_.hcursor.get[Boolean]("used").toOption),
        Some(true)
      )

      val (modStatus, modBody) = put("pkl-tabs.pkl", "// nothing names me")
      assertEquals(modStatus, Status.Ok)
      assertEquals(
        parse(modBody).toOption
          .flatMap(_.hcursor.get[Boolean]("used").toOption),
        Some(false)
      )
      // A note, not a gate: the bytes landed either way.
      assertEquals(os.read(ws / "pkl-tabs.pkl"), "// nothing names me")
    }
  }

  test("files sent together are all written, or none where one may not be") {
    workspace { ws =>
      def post(files: (String, String)*) = routes(ws).orNotFound
        .run(
          Request[IO](Method.POST, uri"/edit/files").withEntity(
            files
              .map((file, text) =>
                Json.obj("file" -> file.asJson, "text" -> text.asJson)
              )
              .asJson
          )
        )
        .flatMap(resp => resp.bodyText.compile.string.map(resp.status -> _))
        .unsafeRunSync()

      val site = os.read(ws / "site.pkl")
      val (status, body) = post(
        "new.pkl" -> "// new",
        "lib/components.pkl" -> "// ours",
        "site.pkl" -> site
      )
      assertEquals(status, Status.Ok)
      assertEquals(
        parse(body).toOption.get.asArray.get.toList
          .map(f =>
            f.hcursor.get[String]("written").toOption.get ->
              f.hcursor.get[Boolean]("changed").toOption.get
          ),
        List(
          "new.pkl" -> true,
          "lib/components.pkl" -> true,
          "site.pkl" -> false
        )
      )
      assertEquals(os.read(ws / "lib" / "components.pkl"), "// ours")

      val (refused, why) =
        post("new.pkl" -> "// newer", "../up.pkl" -> "", "lib/a/b.pkl" -> "")
      assertEquals(refused, Status.Forbidden)
      assert(why.contains("../up.pkl, lib/a/b.pkl"), clue = why)
      assertEquals(os.read(ws / "new.pkl"), "// new")
    }
  }

  test(
    "an identical write is reported unchanged, and does not touch the file"
  ) {
    // Touching the file fires the watcher, which re-evaluates the site (seconds
    // on a Pi) and reloads every connected browser.
    workspace { ws =>
      def put(name: String, body: String) = routes(ws).orNotFound
        .run(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/edit/file/$name"))
            .withEntity(body)
        )
        .flatMap(resp => resp.body.through(fs2.text.utf8.decode).compile.string)
        .unsafeRunSync()

      def changed(body: String) = parse(body).toOption
        .flatMap(_.hcursor.get[Boolean]("changed").toOption)

      val target = ws / "pkl-tabs.pkl"
      assertEquals(changed(put("pkl-tabs.pkl", "// first")), Some(true))
      val afterFirst = os.mtime(target)

      // The mtime standing still is the half the watcher reads.
      assertEquals(changed(put("pkl-tabs.pkl", "// first")), Some(false))
      assertEquals(os.mtime(target), afterFirst)
      assertEquals(os.read(target), "// first")

      assertEquals(changed(put("pkl-tabs.pkl", "// second")), Some(true))
      assertEquals(os.read(target), "// second")
    }
  }

  test("a save is of the text the editor had, or is told what is there now") {
    workspace { ws =>
      val file = ws / "pkl-tabs.pkl"
      // The text that is there instead, if it is refused.
      def save(text: String, replaces: String): Option[String] =
        EditorFiles(ws)
          .save(List("pkl-tabs.pkl"), text, replaces)
          .unsafeRunSync()
          .flatMap(_.left.toOption)

      os.write.over(file, "// one\r\n// two")
      assertEquals(save("// mine", "// one\n// two"), None)
      assertEquals(os.read(file), "// mine")

      os.write.over(file, "// theirs")
      assertEquals(
        save("// mine too", "// mine"),
        Some("// theirs")
      )
      assertEquals(os.read(file), "// theirs")
      assertEquals(save("// mine too", "// theirs"), None)
      assertEquals(os.read(file), "// mine too")

      // Nothing is lost where both wrote the same.
      assertEquals(save("// mine too", "// mine"), None)

      val _ = os.remove(file)
      assertEquals(save("// back", "// mine too"), Some(""))
      assertEquals(save("// back", ""), None)
      assertEquals(os.read(file), "// back")
    }
  }

  test("a file is read and written by any name that stays in its directory") {
    workspace { ws =>
      def put(name: String) =
        routes(ws).orNotFound
          .run(
            Request[IO](
              Method.PUT,
              Uri(path = path"/edit/file/" / name)
            ).withEntity("// mine")
          )
          .unsafeRunSync()
          .status

      List("første etasje.pkl", "gång-2.pkl").foreach { name =>
        assertEquals(put(name), Status.Ok, clue = name)
        assertEquals(os.read(ws / name), "// mine")
        assertEquals(text(ws, name), Some("// mine"))
      }
      List("..", "../up.pkl", ".hidden.pkl", "a/../../up.pkl", "a\\b.pkl")
        .foreach { name =>
          assertEquals(put(name), Status.Forbidden, clue = name)
          assertEquals(
            EditorFiles(ws).text(name.split("/").toList).unsafeRunSync(),
            None,
            clue = name
          )
        }
    }
  }

  test("PklProject is readable and writable; its lockfile is neither") {
    workspace { ws =>
      assert(text(ws, "PklProject").isDefined)
      assertEquals(text(ws, "PklProject.deps.json"), None)

      val written = routes(ws).orNotFound
        .run(
          Request[IO](Method.PUT, uri"/edit/file/PklProject")
            .withEntity("amends \"edited\"")
        )
        .unsafeRunSync()
      // `used` is false: the entrypoint does not import the manifest.
      assertEquals(written.status, Status.Ok)
      assertEquals(os.read(ws / "PklProject"), "amends \"edited\"")

      // Generated, so a write would be undone by the next resolve.
      val lockfile = routes(ws).orNotFound
        .run(
          Request[IO](Method.PUT, uri"/edit/file/PklProject.deps.json")
            .withEntity("{}")
        )
        .unsafeRunSync()
      assertEquals(lockfile.status, Status.Forbidden)
    }
  }
}
