package fh.view.build

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import org.pkl.core.{Evaluator, ModuleSource}

/** The site the add-on brings, `dashboards/admin_site.pkl`, as its wire JSON:
  * evaluated by the build (`adminSite` in `build.sbt`), since it reads no home
  * and an evaluation is seconds on a Pi.
  */
object AdminSite {

  /** `<admin_site.pkl> <out>`: the build's. */
  def main(args: Array[String]): Unit = {
    val evaluator = Evaluator.preconfigured()
    try
      os.write.over(
        os.Path(args(1)),
        evaluator.evaluateOutputText(
          ModuleSource.path(os.Path(args(0)).toNIO)
        ),
        createFolders = true
      )
    finally evaluator.close()
  }

  def json: IO[Json] =
    IO.blocking(
      os.read(os.resource(using getClass.getClassLoader.nn) / "admin_site.json")
    ).flatMap(io.circe.parser.parse(_).liftTo[IO])
}
