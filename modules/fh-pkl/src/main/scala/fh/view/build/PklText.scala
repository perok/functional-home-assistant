package fh.view.build

import org.pkl.core.{Evaluator, ModuleSource}

/** `<module.pkl> <out>`: the module's own output, for what the sbt build
  * evaluates.
  */
object PklText {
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
}
