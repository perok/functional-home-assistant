package fh.view.runtime

import fh.view.runtime.render.{CompiledTheme, Renderer}
import fh.view.model.{Dashboard, Ready, Theme}

/** A renderer over a dashboard built in Scala. One the build would refuse
  * throws, so no fixture renders what production cannot reach, and so does a
  * card that cannot be shown, which a page would go on without.
  */
object TestRenderer {
  def apply(dashboard: Dashboard): Renderer =
    dashboard.validated match
      case Right(v) =>
        new Renderer(v) {
          override def cannotShow(node: Ready.Node, e: Throwable): String =
            throw e
        }
      case Left(errs) =>
        throw IllegalArgumentException(
          errs.mkString("invalid dashboard:\n", "\n", "")
        )
}

/** Compiled as written in its own theme, or an empty one: a fixture that sets
  * none is not about its theme.
  */
extension (dashboard: Dashboard)
  def validated: Either[List[String], Dashboard.Validated] =
    dashboard.compiledIn(
      CompiledTheme(dashboard.theme.getOrElse(Theme()), identity, identity),
      _ => None
    )
