package fh.view.runtime

import fh.view.build.SourceEval
import fh.view.fetch.Lives
import fh.view.testkit.PklWorkspace
import io.circe.Decoder

/** A provider is declared twice, in Scala for what answers and in Pkl for who
  * writes a card: each name on one side is on the other. The Pkl module is
  * found by the provider's name.
  */
class ShippedProvidersSuite extends munit.FunSuite {

  ShippedProviders.all.foreach { p =>
    test(s"${p.name}: a card can ask for what is answered, and nothing else") {
      assertEquals(
        written(p.name),
        Written(
          p.fetches
            .map(f => (f.name, f.gives.wire, p.lives == Lives.WithSession))
            .toSet,
          p.commands.map(_.name).toSet
        )
      )
    }
  }

  /** A fetch's name, what it gives and whether it is one session's. */
  private case class Written(
      fetches: Set[(String, String, Boolean)],
      commands: Set[String]
  ) derives Decoder

  private def written(provider: String): Written = {
    val ws = os.temp.dir()
    val _ = PklWorkspace.bootstrap(ws)
    os.write(
      ws / "probe.pkl",
      s"""import "pkl:reflect"
         |import "@fh-dashboard/core/slot.pkl" as slotMod
         |import "@fh-dashboard/providers/$provider.pkl" as its
         |
         |local found = reflect.Module(its)
         |
         |// A fetch is a class, since some take an input; a command is a value.
         |fetches = found.classes.values.toList()
         |  .filter((k) -> k.superclass == reflect.Class(slotMod.Fetch))
         |  .map((k) ->
         |    let (of = (n) -> (k.properties.getOrNull(n) ?? k.superclass!!.properties[n]).defaultValue)
         |      if (of.apply("provider") == "$provider")
         |        List(of.apply("name"), of.apply("gives"), of.apply("ofSession"))
         |      else throw("of \\(of.apply("provider"))"))
         |
         |commands = found.moduleClass.properties.keys.toList()
         |  .map((n) -> its.getPropertyOrNull(n))
         |  .filter((a) -> a is slotMod.Command)
         |  .map((a) -> if (a.provider == "$provider") a.name else throw("of \\(a.provider)"))
         |""".stripMargin
    )
    SourceEval
      .eval(ws, "probe.pkl")
      .fold(e => fail(s"the probe failed: $e"), _.value)
      .as[Written]
      .fold(e => fail(s"decode: $e"), identity)
  }
}
