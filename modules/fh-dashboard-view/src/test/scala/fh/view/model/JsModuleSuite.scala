package fh.view.model

import fh.view.runtime.http.FrontendAssets

class JsModuleSuite extends munit.FunSuite {

  test("a script file is one the server ships, by its address") {
    assertEquals(
      JsModule.at("classpath:/web/apex.js").map(_.url),
      Right(FrontendAssets.url("apex"))
    )
    List(
      "classpath:/web/none.js",
      "classpath:/application.conf",
      "classpath://web/apex.js",
      "https://x/web/apex.js",
      FrontendAssets.url("apex")
    ).foreach(address =>
      assertEquals(
        JsModule.at(address),
        Left(s"no script file at '$address'")
      )
    )
  }
}
