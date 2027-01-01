package fh.view.build

import org.pkl.core.{Evaluator, EvaluatorBuilder, ModuleSource}
import org.pkl.core.module.{ModuleKey, ModuleKeyFactory, ModuleKeys}

import java.lang.ref.WeakReference
import java.net.URI
import java.util.Optional

/** Nothing of an evaluation outlives it (ADR 0036). */
class PklUnpinnedSuite extends munit.FunSuite {

  test("a finished evaluation is garbage") {
    // Any miss of the site cache runs the unpinning first.
    val dir = os.temp.dir()
    os.write(dir / "site.pkl", "a = 1\n")
    assert(PklBuild.eval(dir, "site.pkl").isRight)

    val uri = URI.create("pinned:site")
    def evaluated(): WeakReference[ModuleKey] =
      val key = ModuleKeys.synthetic(
        uri,
        """class Row { n: Int; function up(): Int = n + 1 }
          |local rows = List(new Row { n = 1 }, new Row { n = 2 })
          |// Through a class of the site's own, which is what holds the site.
          |a = rows.map((r) -> r.up())
          |b = rows.mapIndexed((i, r) -> i + r.up())
          |c = rows.toMap((r) -> "\(r.up())", (r) -> r.up())
          |d = rows.toSet().filter((r) -> r.up() > 1)
          |""".stripMargin
      )
      val factory: ModuleKeyFactory =
        asked => if (asked == uri) Optional.of(key).nn else Optional.empty().nn
      val evaluator = EvaluatorBuilder
        .preconfigured()
        .addModuleKeyFactory(factory)
        .setAllowedModules(
          java.util.List.of(java.util.regex.Pattern.compile("pinned:|pkl:"))
        )
        .build()
      try {
        val _ = evaluator.evaluateOutputText(ModuleSource.uri(uri))
      } finally evaluator.close()
      new WeakReference(key)

    val site = PklBuild.serialized(evaluated())
    def gone(left: Int): Boolean =
      System.gc()
      site.get() == null || (left > 0 && { Thread.sleep(50); gone(left - 1) })
    assert(gone(20), "a call site of pkl's standard library still holds it")
  }

  test("the unpinning calls every base method that takes a function") {
    val takeFunctions = PklBuild
      .serialized {
        val evaluator = Evaluator.preconfigured()
        try
          evaluator.evaluateOutputText(ModuleSource.text("""
          |import "pkl:reflect"
          |import "pkl:base"
          |
          |local takesFunction = (m) ->
          |  m.parameters.values.any((p) -> p.type.toString().contains("Function"))
          |
          |output {
          |  text = reflect.Module(base).classes.values
          |    .flatMap((c) -> c.methods.filter((_, m) -> takesFunction.apply(m)).keys)
          |    .toSet()
          |    .join("\n")
          |}
          |""".stripMargin))
        finally evaluator.close()
      }
      .linesIterator
      .toSet
    val module = new String(
      getClass.getResourceAsStream(PklBuild.UnpinModule).nn.readAllBytes()
    )
    assert(takeFunctions("mapIndexed"), clue = takeFunctions)
    assertEquals(
      takeFunctions.filterNot(m => module.contains(s".$m(")),
      Set.empty
    )
  }
}
