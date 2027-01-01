package fh.view.runtime

/** The runtime's folders depend one way (the architecture doc, §7). Read from
  * the sources, since the compiler allows a cycle between packages.
  */
class LayersSuite extends munit.FunSuite {

  private val order = List("decide", "render", "session", "http")
  private val named = """\bfh\.view\.runtime\.(\w+)""".r
  private val runtime =
    os.pwd / "modules" / "fh-dashboard-view" / "src" / "main" / "scala" /
      "fh" / "view" / "runtime"

  order.zipWithIndex.foreach { (folder, at) =>
    test(s"$folder names nothing of a folder above it") {
      val files = os.list(runtime / folder).filter(_.ext == "scala")
      assert(files.nonEmpty, clue = runtime / folder)
      val above = for {
        file <- files
        found <- named.findAllMatchIn(os.read(file)).map(_.group(1))
        if order.indexOf(found) > at
      } yield s"${file.last} names $found"
      assertEquals(above.distinct.toList, Nil)
    }
  }
}
