package fh.view.runtime

import fh.view.runtime.session.PageWire
import fh.view.runtime.decide.Reached
import fh.view.runtime.decide.VarKey
import cats.effect.IO
import org.http4s.{Method, Request, Uri}

/** Where a request says its client is: the read that decides resume vs repaint
  * on every reconnect.
  */
class CursorSuite extends munit.FunSuite {

  private def get(query: String): Request[IO] =
    Request[IO](
      Method.GET,
      Uri.unsafeFromString(s"/sse/dashboard/d/patch$query")
    )

  private def signals(json: String): Request[IO] =
    get("?datastar=" + java.net.URLEncoder.encode(json, "UTF-8"))

  private def store(fields: String): String =
    s"""{"${PageWire.CursorSignal}":{$fields}}"""

  private val whole = store(
    s""""${PageWire.ReloadHashSignal}":"h","${PageWire.PatchHashSignal}":"s",""" +
      s""""p0":{"${PageWire.SendSignal}":2,"${PageWire.OwnSignal}":5}"""
  )

  private val params =
    s"?${PageWire.cursorParam(PageWire.ReloadHashSignal)}=hq" +
      s"&${PageWire.cursorParam(PageWire.PatchHashSignal)}=sq" +
      s"&${PageWire.cursorParam(PageWire.partField(0, PageWire.SendSignal))}=1" +
      s"&${PageWire.cursorParam(PageWire.partField(0, PageWire.OwnSignal))}=3"

  test("the numbers of another page's receipt are none of this one's") {
    val path = fh.view.model.Dashboard.PathKey.committedSignal
    def received(page: String) = signals(
      whole.dropRight(1) + s""","$path":"$page"}"""
    )
    val here = fh.view.model.PagePath(List("home", "room"))
    assertEquals(
      PageWire.cursorAt(received("home/room"), here),
      PageWire.cursorOf(signals(whole))
    )
    assertEquals(
      PageWire.cursorAt(received("home"), here),
      Some(PageWire.Cursor("h", "s", Nil))
    )
  }

  test("a complete signal cursor is read, and beats the document's params") {
    val req =
      get(params + "&datastar=" + java.net.URLEncoder.encode(whole, "UTF-8"))
    assertEquals(
      PageWire.cursorOf(req),
      Some(PageWire.Cursor("h", "s", List(Reached(2L, 5L))))
    )
    assertEquals(PageWire.cursorAnomaly(req), None)
  }

  test(
    "no signal store at all is a FIRST connect: the params are the carrier"
  ) {
    val req = get(params)
    assertEquals(
      PageWire.cursorOf(req),
      Some(PageWire.Cursor("hq", "sq", List(Reached(1L, 3L))))
    )
    // A fresh document has no store yet; that is what the params are for.
    assertEquals(PageWire.cursorAnomaly(req), None)
  }

  test(
    "a signal store with a PARTIAL cursor is reported, not silently ignored"
  ) {
    // A present store missing one field read like a first connect, so the
    // resume fell back to params frozen at render and re-derived the page on
    // every reconnect: correct output, at a cost nothing revealed.
    val partial = store(
      s""""${PageWire.ReloadHashSignal}":"h","${PageWire.PatchHashSignal}":"s""""
    )
    val req =
      get(params + "&datastar=" + java.net.URLEncoder.encode(partial, "UTF-8"))
    assert(
      PageWire.cursorAnomaly(req).isDefined,
      clue = PageWire.cursorAnomaly(req)
    )
    // Falling back is the safe direction; the warning is what makes it visible.
    assertEquals(
      PageWire.cursorOf(req),
      Some(PageWire.Cursor("hq", "sq", List(Reached(1L, 3L))))
    )
  }

  test("an EMPTY store is a first connect, not a missing cursor") {
    // Datastar sets `datastar` on every GET, so a first connect arrives as
    // `{}`: `data-init` fires before descendants' `data-signals` merge. Reading
    // "the param is here" as a reconnect made every page load an anomaly.
    val req =
      get(params + "&datastar=" + java.net.URLEncoder.encode("{}", "UTF-8"))
    assertEquals(PageWire.cursorAnomaly(req), None)
    assertEquals(
      PageWire.cursorOf(req),
      Some(PageWire.Cursor("hq", "sq", List(Reached(1L, 3L))))
    )
  }

  /** What every page load sends: the shell seeds `conn` and the page's `popups`
    * variable, both in [[PageWire.SseInclude]], so the store is never `{}`.
    * Read as a cursor, each load warned (D1's finding).
    */
  test(
    "a first connect's store carries conn and the popups variable, and no cursor"
  ) {
    val firstStore =
      s"""{"${PageWire.ConnSignal}":"c1",""" +
        s""""$popupsSignal":""}"""
    val req =
      get(
        params + "&datastar=" + java.net.URLEncoder.encode(firstStore, "UTF-8")
      )
    assertEquals(PageWire.cursorAnomaly(req), None)
    assertEquals(PageWire.connOf(req), Some("c1"))
    assertEquals(
      PageWire.cursorOf(req),
      Some(PageWire.Cursor("hq", "sq", List(Reached(1L, 3L))))
    )
    // A reconnect carries the cursor the opening frame set, beside the same two.
    val again = signals(
      firstStore.dropRight(1) + "," + whole.drop(1)
    )
    assertEquals(
      PageWire.cursorOf(again),
      Some(PageWire.Cursor("h", "s", List(Reached(2L, 5L))))
    )
  }

  test("a page of two parts carries each one's numbers, by either carrier") {
    val two = PageWire.Cursor("h", "s", List(Reached(2L, 5L), Reached(4L, 1L)))
    val restored =
      PageWire.Restore("c1", Some(two)).query.replace("&amp;", "&")
    assertEquals(PageWire.cursorOf(get(restored)), Some(two))
    val part = (r: Reached) =>
      s"""{"${PageWire.SendSignal}":${r.store},"${PageWire.OwnSignal}":${r.own}}"""
    val req = signals(
      store(
        s""""${PageWire.ReloadHashSignal}":"h","${PageWire.PatchHashSignal}":"s",""" +
          s""""p0":${part(two.sends(0))},"p1":${part(two.sends(1))}"""
      )
    )
    assertEquals(PageWire.cursorOf(req), Some(two))
  }

  test("a page from before the numbers had parts keeps its hashes") {
    // Without them its repaint could not tell that its head is stale.
    val old = s""""${PageWire.SendSignal}":2,"${PageWire.OwnSignal}":5"""
    val hashes =
      s""""${PageWire.ReloadHashSignal}":"h","${PageWire.PatchHashSignal}":"s","""
    val req = get(
      s"?${PageWire.cursorParam(PageWire.ReloadHashSignal)}=h" +
        s"&${PageWire.cursorParam(PageWire.PatchHashSignal)}=s" +
        s"&${PageWire.cursorParam(PageWire.SendSignal)}=1" +
        "&datastar=" +
        java.net.URLEncoder.encode(store(hashes + old), "UTF-8")
    )
    assertEquals(
      PageWire.cursorOf(req),
      Some(PageWire.Cursor("h", "s", Nil))
    )
  }

  private val popupsSignal =
    VarKey(fh.view.model.Dashboard.PageRootId, "popups").committedSignal

  test("the SSE include actually names everything a reconnect must carry") {
    // The include and the default exclude are ANDed, so this regex is all a
    // reconnect tells the server, and a wrong one degrades resume silently.
    val include = PageWire.SseInclude.r
    List(
      PageWire.cursorParam(PageWire.ReloadHashSignal),
      PageWire.cursorParam(PageWire.PatchHashSignal),
      PageWire.cursorParam(PageWire.partField(0, PageWire.SendSignal)),
      PageWire.cursorParam(PageWire.partField(0, PageWire.OwnSignal)),
      PageWire.ConnSignal,
      PageWire.QuerySignal,
      popupsSignal
    ).foreach(n =>
      assert(include.findFirstIn(n).isDefined, clue = (n, PageWire.SseInclude))
    )
    // Per-connection client state stays local.
    List("_val_c_3", PageWire.ReloadSignal, "_sse").foreach(n =>
      assert(include.findFirstIn(n).isEmpty, clue = (n, PageWire.SseInclude))
    )
    // A tab's selection rides as its variable's committed signal instead.
    assert(include.findFirstIn("ui_c_0").isEmpty, clue = PageWire.SseInclude)
  }

  test("a reconnect carries a committed node variable, not its pending ask") {
    // A declarer id can hold `__` itself (a case's), so the shapes are the
    // server's own spelling rather than hand-written ones.
    val include = PageWire.SseInclude.r
    val declarer: fh.view.model.NodeId =
      fh.view.model.NodeId.derived("s_detail__c_0")
    val committed = VarKey(declarer, "window").committedSignal
    assert(include.findFirstIn(committed).isDefined, clue = committed)
    val pending = committed + "__pending"
    assert(include.findFirstIn(pending).isEmpty, clue = pending)
  }
}
