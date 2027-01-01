package fh.view.functional

import fh.view.testkit.DumpOnTimeout

import cats.effect.IO
import fh.view.model.Access
import fh.view.runtime.TestDashboard
import fh.view.testkit.Scene

import scala.concurrent.duration.*

/** Base for the end-to-end functional suites (ADR 0009) against a stubbed HA. A
  * test declares only its world through a [[Scene]], which derives the seeded
  * entities from the dashboard.
  */
abstract class FunctionalSuite extends DumpOnTimeout {

  protected def scene: Scene = Scene.empty

  /** The timeout makes a missed SSE fragment fail fast rather than hang. */
  def withServer[A](
      scene: Scene,
      access: Access = Access.default
  )(f: TestDashboard => IO[A]): IO[A] =
    TestDashboard
      .resource(scene.dashboard, scene.entities, access = access)
      .use(f)
      .timeout(60.seconds)

  /** For [[TestDashboard.sentAfter]]'s result. */
  def carries(marker: String)(sent: String): Unit =
    assert(sent.contains(marker), clue = sent)
}
