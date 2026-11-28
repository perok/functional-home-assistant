package fh.view.build

import fh.view.testkit.{HouseFixture, PklWorkspace}
import io.circe.Json

/** The add-on may evaluate in a worker (`FH_PKL_EVAL=worker`) while dev runs
  * and tests stay in process: this is what keeps the two the same evaluation.
  */
class PklEvalWorkerSuite extends munit.FunSuite {

  private val dump = PklDump.render(
    Json.obj(
      "areas" -> Json.obj(),
      "floors" -> Json.obj(),
      "entities" -> Json.fromFields(HouseFixture.all.map(_.toDumpEntry))
    )
  )

  /** The bundled starter, which renders every dump list it is given. */
  private def starter(): os.Path = {
    val ws = os.temp.dir() / "fh-dashboards"
    val _ = PklWorkspace.bootstrap(ws, dump)
    ws
  }

  private def run(
      mode: PklEvalMode,
      ws: os.Path,
      entry: String = Site.EntryFile
  ): Either[String, SourceEval.Result] =
    PklBuild.evalWith(mode, ws, entry)

  test("the worker renders the same site JSON as an in-process evaluation") {
    val ws = starter()
    val inProcess = run(PklEvalMode.InProcess, ws).fold(e => fail(e), _.value)
    val worker = run(PklEvalMode.Worker, ws).fold(e => fail(e), _.value)
    assert(inProcess.asObject.exists(_.contains("dashboards")), "no site")
    assertEquals(worker, inProcess)
  }

  test("one worker serves several evaluations") {
    // Two workspaces, each with its own cache, so the site-eval cache cannot
    // answer the second: both really go through the one worker process.
    val results =
      List(starter(), starter()).map(ws => run(PklEvalMode.Worker, ws))
    results.foreach(r => assert(r.isRight, s"$r"))
    // The imports are the two workspaces' paths; the site is what must match.
    assertEquals(
      results(0).map(_.value),
      results(1).map(_.value)
    )
  }

  test("a Pkl error crosses the process boundary as the author's message") {
    val ws = starter()
    os.write.over(ws / "broken.pkl", "x = nope\n")
    val result = run(PklEvalMode.Worker, ws, "broken.pkl")
    assert(result.isLeft, s"expected an error, got $result")
    assert(result.left.exists(_.contains("nope")), s"$result")
  }
}
