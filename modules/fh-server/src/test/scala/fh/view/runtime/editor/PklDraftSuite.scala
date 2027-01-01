package fh.view.runtime.editor

import cats.effect.IO
import fh.view.build.PklDraft
import munit.CatsEffectSuite

class PklDraftSuite extends CatsEffectSuite {

  test("a login is neither copied into a draft nor makes it start over") {
    DraftFixture.workspace.use(ws =>
      IO.blocking {
        val settings = ws.dir / ".fh"
        def login(token: String): Unit =
          List("sessions.json", "user_secret.json").foreach(name =>
            os.write.over(
              settings / name,
              s"""{ "token": "$token" }""",
              createFolders = true
            )
          )
        val pkl = PklDraft(ws.dir)
        def home(): os.Path = {
          val step = pkl
            .eval(Map("a.pkl" -> "a = 1"), List("a.pkl"), keep = true)
            .fold(why => fail(why), identity)
          // Of `<home>/<step>/a.pkl`.
          step.files.head / os.up / os.up
        }
        try {
          login("secret-one")
          val at = home()
          // Starting over empties the directory.
          os.write(at / "still-here", "")
          login("secret-two")
          assertEquals(home(), at)
          assert(os.exists(at / "still-here"))
          assertEquals(
            os.walk(at)
              .filter(os.isFile(_))
              .filter(os.read(_).contains("secret-")),
            Seq.empty
          )
          assert(os.exists(at / "PklProject"))
        } finally pkl.close()
      }
    )
  }
}
