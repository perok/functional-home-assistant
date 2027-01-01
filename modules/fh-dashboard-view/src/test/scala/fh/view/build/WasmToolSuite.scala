package fh.view.build

import fh.view.build.Minifier.{Lang, Piece}

/** What the minifier may do to a piece, beyond making it shorter. */
class WasmToolSuite extends munit.FunSuite {

  private lazy val tool = WasmTool()

  private def css(source: String) = tool(Piece(Lang.Css, source))
  private def script(source: String) = tool(Piece(Lang.Setup, source))

  test("rules stay where they are, so the cascade does") {
    // The three CSS layers are told apart by order alone (ADR 0020).
    assertEquals(
      css(
        """.a { color: red; }
          |.b { color: blue; }
          |.a { margin: 0; }
          |.b { margin: 0; }
          |""".stripMargin
      ),
      Right(".a{color:red}.b{color:#00f}.a{margin:0}.b{margin:0}")
    )
  }

  test("a width query keeps the spelling every browser reads") {
    assertEquals(
      css("@media (min-width: 600px) { .a { gap: 1px } }"),
      Right("@media (min-width:600px){.a{gap:1px}}")
    )
  }

  test("CSS newer than the minifier, or unknown to it, goes through") {
    List(
      ".a{&:hover{color:red}}" -> "&:hover",
      "@layer base{.a{color:red}}" -> "@layer base",
      "@container (min-width:300px){.a{color:red}}" -> "@container",
      ".a:has(>.b){color:red}" -> ":has(>.b)",
      ".a{color:color-mix(in srgb,var(--x) 14%,transparent)}" -> "color-mix",
      ".a{color:light-dark(red,blue)}" -> "light-dark",
      "@property --x{syntax:\"<length>\";inherits:false;initial-value:0px}" -> "@property --x",
      "@starting-style{.a{opacity:0}}" -> "@starting-style",
      "::view-transition-old(root){animation:none}" -> "::view-transition-old(root)",
      ".a{anchor-name:--b}" -> "anchor-name:--b",
      ".a::some-new-part{color:red}" -> "::some-new-part",
      ".a:some-new-state{color:red}" -> ":some-new-state",
      ".a{some-new-property:1 2 wide}" -> "some-new-property:1 2 wide",
      "@some-new-rule x{.a{color:red}}" -> "@some-new-rule x"
    ).foreach { (source, kept) =>
      val out = css(source)
      assert(out.exists(_.contains(kept)), clue = (source, out))
    }
  }

  test("a script keeps its free names, its return and its effects") {
    assertEquals(
      script(
        """// el is the caller's
          |const stop = () => el.remove();
          |el.addEventListener("x", stop);
          |return stop;
          |""".stripMargin
      ).map(_.count(_ == '\n')),
      Right(0)
    )
    val out = script("const undo = () => el.remove(); return undo")
    assert(out.exists(_.contains("el.remove()")), clue = out)
    assert(out.exists(_.contains("return")), clue = out)
  }

  test("no syntax newer than the author wrote is introduced") {
    val old = script("if (a && a.b) f(a === null || a === undefined ? 1 : a)")
    assert(old.exists(o => !o.contains("?.") && !o.contains("??")), clue = old)
    val own = script("f(a?.b ?? 1)")
    assert(own.exists(_.contains("a?.b??1")), clue = own)
  }

  test("what does not parse says where") {
    val badCss = css(".a { color: red }\n.b { color: }\n}")
    assert(badCss.left.exists(_.contains("(line 3")), clue = badCss)
    val badScript = script("f();\n  function ( {")
    assert(badScript.left.exists(_.contains("(line 2, col ")), clue = badScript)
  }

  test("text outside ASCII comes back as it was") {
    assertEquals(
      css(".a::after { content: \"°C – 日本\" }"),
      Right(".a:after{content:\"°C – 日本\"}")
    )
    assertEquals(script("f('å°😀')").map(_.contains("å°😀")), Right(true))
  }
}
