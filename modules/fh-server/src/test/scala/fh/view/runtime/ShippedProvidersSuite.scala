package fh.view.runtime

import fh.view.build.SourceEval
import fh.view.testkit.PklWorkspace

/** A provider is declared twice, in Scala for what answers and in Pkl for who
  * writes a card: each name on one side is on the other. The Pkl module is
  * found by the provider's name.
  */
class ShippedProvidersSuite extends munit.FunSuite {

  ServerApp.declared.foreach { p =>
    test(s"${p.name}: a card can ask for what is answered, and nothing else") {
      assertEquals(
        written(p.name),
        Map("Fetch" -> p.fetches.toSet, "Command" -> p.commands.toSet)
      )
    }
  }

  private def written(provider: String): Map[String, Set[String]] = {
    val ws = os.temp.dir()
    val _ = PklWorkspace.bootstrap(ws)
    os.write(
      ws / "probe.pkl",
      s"""import "pkl:reflect"
         |import "@fh-dashboard/core/slot.pkl" as slotMod
         |import "@fh-dashboard/providers/$provider.pkl" as its
         |
         |local all: List<Any> =
         |  reflect.Module(its).moduleClass.properties.keys.toList()
         |    .map((n) -> its.getPropertyOrNull(n))
         |
         |local function named(asks: List<Any>): List<String> =
         |  asks.map((a) -> if (a.provider == "$provider") a.name else throw("of \\(a.provider)"))
         |
         |Fetch = named(all.filter((a) -> a is slotMod.Fetch))
         |Command = named(all.filter((a) -> a is slotMod.Command))
         |""".stripMargin
    )
    SourceEval
      .eval(ws, "probe.pkl")
      .fold(e => fail(s"the probe failed: $e"), _.value)
      .as[Map[String, Set[String]]]
      .fold(e => fail(s"decode: $e"), identity)
  }
}
