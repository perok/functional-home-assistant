package fh.view.testkit

import cats.effect.{IO, Resource}
import fh.view.runtime.render.SseFrame
import io.circe.{Decoder, Json, JsonObject}
import io.circe.syntax.*
import org.jsoup.Jsoup
import org.jsoup.nodes.{DataNode, Document, Element, Node, TextNode}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** A page for the model-based oracle, run by the page's own shell and the
  * vendored Datastar on a linkedom document in a [[JsHost]] context
  * (`src/test/js/oracle`): the page GET loaded, then every frame the stream
  * sent applied in order, each handler, seed, binding and URL mirror doing what
  * it does in a browser.
  *
  * Nothing happens between calls: the page's timers are one queue that every
  * call here runs dry before it returns, so a page is always settled, and its
  * fetches wait for the host. The stream (`data-init`'s `@get`) is held open
  * and never answered; its frames arrive through [[apply]]. Any other request
  * waits in [[requests]] for [[answer]].
  *
  * [[view]] is what the oracle compares: the page card's root as the page shows
  * it, in canonical form.
  */
final class FakePage private (context: JsHost#Context) extends AutoCloseable {

  private def call(name: String, args: Json*): Json =
    context.call("__page", name, args*)

  private def ask[A: Decoder](name: String, args: Json*): A =
    call(name, args*).as[A].fold(throw _, identity)

  private def settle(): Unit = context.exhaust("__page", "step")

  private val badFrames = List.newBuilder[String]

  /** What the page logged as a warning or error — a patch that found no target
    * (a remove's absence is not one: set member removal relies on it), an
    * expression that threw — and any frame carrying a null signal, or a value
    * in its HTML, which only a page load has (ADR 0017).
    */
  def misses: List[String] =
    badFrames.result() ++ io.circe.parser
      .decode[List[String]](ask("problems"))
      .fold(throw _, identity)

  def signal(path: String): Option[Json] =
    ask[Option[String]]("signal", path.asJson)
      .map(io.circe.parser.parse(_).fold(throw _, identity))

  def apply(frame: SseFrame): Unit =
    apply(frame.eventType.getOrElse(""), frame.data.getOrElse(""))

  def apply(eventType: String, data: String): Unit = {
    if (eventType == "datastar-patch-signals")
      io.circe.parser
        .parse(
          data.linesIterator
            .collect { case l if l.startsWith("signals ") => l.drop(8) }
            .mkString("\n")
        )
        .toOption
        .foreach(
          _.foldWith(FakePage.NullFinder)
            .foreach(p => badFrames += s"null signal $p in $data")
        )
    else if (data.contains(" data-signals=\""))
      badFrames += s"a value in the HTML of a send: $data"
    val _ = call("apply", eventType.asJson, data.asJson)
    settle()
  }

  def html: String = ask("html")

  private def doc: Document = Jsoup.parse(html)

  /** Every `@post` URL a click handler on the page holds, in document order:
    * what a viewer could press. Popup opens and closes included.
    */
  def presses: List[String] =
    doc
      .select("*")
      .asScala
      .toList
      .flatMap(
        _.attributes.asScala.toList
          .filter(_.getKey.startsWith("data-on:click"))
          .map(_.getValue)
      )
      .flatMap(FakePage.PostUrl.findAllMatchIn(_).map(_.group(1)))
      .distinct

  /** Clicks the first element whose click handler posts to `path`. */
  def press(path: String): Unit = {
    if (!ask[Boolean]("press", path.asJson))
      throw IllegalArgumentException(s"nothing on the page posts to $path")
    settle()
  }

  /** Back (-1) or Forward (1), if the tab has that entry; whether it had. */
  def go(by: Int): Boolean = {
    val went = ask[Boolean]("go", by.asJson)
    settle()
    went
  }

  /** The views from the dashboard's first entry up to the current one. */
  def views: List[String] =
    io.circe.parser
      .decode[List[String]](ask("views"))
      .fold(throw _, identity)

  /** The tab's entries, which a page loaded in this one's place takes on. */
  def history: String = ask("history")

  /** The requests the page made that wait for an answer. */
  def requests: List[FakePage.Request] =
    io.circe.parser
      .parse(ask("requests"))
      .flatMap(_.as[List[JsonObject]])
      .fold(throw _, identity)
      .map(o =>
        FakePage.Request(
          o("id").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(-1),
          o("method").flatMap(_.asString).getOrElse(""),
          o("path").flatMap(_.asString).getOrElse(""),
          o("body").flatMap(_.asString).getOrElse(""),
          o("back").flatMap(_.asString).filter(_.nonEmpty)
        )
      )

  def answer(id: Int, status: Int, mediaType: String, body: String): Unit = {
    val _ = call(
      "answer",
      id.asJson,
      status.asJson,
      mediaType.asJson,
      body.asJson
    )
    settle()
  }

  /** The request finds no server: its fetch rejects. */
  def unreachable(id: Int): Unit = {
    val _ = call("unreachable", id.asJson)
    settle()
  }

  /** The `conn` the page was minted under. */
  def conn: String =
    signal("conn")
      .flatMap(_.asString)
      .getOrElse(throw IllegalStateException("no conn signal"))

  /** A handler asked the browser to reload: it does, at [[query]]. */
  def reloadAsked: Boolean = ask("reloaded")

  /** The stream request the page makes next, as Datastar builds it from the
    * signals its `filterSignals` lets through: the load's own, or, once that is
    * taken, the retry the stream's end makes. What a reconnect carries.
    */
  def streamRequest: String = {
    def take = ask[Option[String]]("takeStream")
    take.getOrElse {
      val _ = call("endStreams")
      settle()
      take.getOrElse(throw IllegalStateException("the page made no stream"))
    }
  }

  /** The query a refresh of this page sends: what its URL mirrors wrote. */
  def query: String =
    Option(java.net.URI.create(ask("url")).getRawQuery)
      .filter(_.nonEmpty)
      .fold("")("?" + _)

  /** The tab's history, oldest first: each entry's query, and whether the URL
    * mirror pushed it.
    */
  def entries: List[(String, Boolean)] =
    io.circe.parser
      .parse(ask("entries"))
      .flatMap(_.as[List[JsonObject]])
      .fold(throw _, identity)
      .map(o =>
        (
          o("query").flatMap(_.asString).getOrElse(""),
          o("pushed").flatMap(_.asBoolean).getOrElse(false)
        )
      )

  /** The ids of `id`'s element and its siblings, in page order. */
  def siblingIds(id: String): Option[List[String]] =
    Option(doc.getElementById(id))
      .flatMap(e => Option(e.parent))
      .map(_.children.asScala.toList.map(_.id))

  /** The page card's root (`#c` and the popup host on a fixture with none), in
    * canonical form. A seed is left out, a morph not having to resend one whose
    * values a signals frame moved, and so is `fh-error`, a refusal's report to
    * the page that pressed, which no load restates. A `data-bind` control shows
    * its signal, not its `value` or `checked`, so that is what it is held to.
    */
  def view: String = {
    val d = doc
    // The outermost page card's root holds it all; a fixture built in Scala roots at `c`.
    (if d.getElementById("site_root") != null then List("site_root")
     else if d.getElementById("root") != null then List("root")
     else List("c", "popups")) .flatMap(id =>
      Option(d.getElementById(id)).map(id -> _)
    )
    .map { (id, e) =>
      val c = e.clone()
      c.select("*").asScala.foreach { el =>
        el.attributes.asScala.toList
          .map(_.getKey)
          .filter(_.startsWith("data-signals"))
          .foreach(k => { val _ = el.removeAttr(k) })
        if (el.hasAttr("data-bind")) {
          val _ = el
            .removeAttr("value")
            .removeAttr("checked")
            .attr(
              "shows",
              signal(el.attr("data-bind"))
                .fold("")(v => v.asString.getOrElse(v.noSpaces))
            )
        }
        val _ = el.removeClass("fh-error")
        if (el.attr("class").isEmpty) { val _ = el.removeAttr("class") }
      }
      s"#$id\n" + FakePage.canonical(c)
    }
    .mkString("\n")
  }

  def close(): Unit = context.close()
}

object FakePage {

  /** `back`: a Back's token, its post's one header the server reads. */
  case class Request(
      id: Int,
      method: String,
      path: String,
      body: String,
      back: Option[String]
  )

  /** The page's script, compiled once for every page a suite loads. A context
    * per page keeps no state between pages.
    */
  final class Loader private[FakePage] (js: JsHost, script: JsHost.Script) {

    /** The page `html`, as served at `url` (absolute), settled: in a new tab of
      * a browser of `kind`, or in the tab whose [[FakePage.history]] is given.
      */
    def load(
        html: String,
        url: String,
        history: Option[String] = None
    ): FakePage = {
      val context = js.open(
        List("__html" -> html, "__url" -> url) ++
          history.map("__history" -> _)*
      )
      try {
        context.run(script)
        val page = new FakePage(context)
        page.settle()
        page
      } catch {
        case NonFatal(e) => context.close(); throw e
      }
    }
  }

  val runtime: Resource[IO, Loader] =
    JsHost.start.evalMap(js =>
      IO.blocking(
        Loader(
          js,
          js.compile(
            "oracle-page.js",
            JsHost.resource("/fh/oracle-page.js")
          )
        )
      )
    )

  /** The oracle's equality: nothing sent missed its target, and the page is the
    * one `fresh`, a new GET at its [[query]], gives.
    */
  def matches(page: FakePage, fresh: FakePage): hedgehog.Result = {
    val (a, b) = (page.view, fresh.view)
    val missed = page.misses
    hedgehog.Result
      .assert(missed.isEmpty)
      .log(missed.mkString("missed:\n", "\n", ""))
      .and(
        hedgehog.Result
          .diff(a, b)(_ == _)
          .log(firstDifference(a, b))
      )
  }

  private def firstDifference(a: String, b: String): String = {
    val (as, bs) = (a.linesIterator.toVector, b.linesIterator.toVector)
    val i =
      as.indices.find(i => i >= bs.size || as(i) != bs(i)).getOrElse(as.size)
    val from = math.max(0, i - 8)
    s"first difference at line $i (patched / fresh):\n" +
      as.slice(from, i + 4).mkString("\n") + "\n-----\n" + bs
        .slice(from, i + 4)
        .mkString("\n")
  }

  private val PostUrl = """@post\('([^']*)'""".r

  private object NullFinder extends Json.Folder[List[String]] {
    def onNull = List("")
    def onBoolean(value: Boolean) = Nil
    def onNumber(value: io.circe.JsonNumber) = Nil
    def onString(value: String) = Nil
    def onArray(value: Vector[Json]) = value.toList.flatMap(_.foldWith(this))
    def onObject(value: JsonObject) =
      value.toList.flatMap((k, v) =>
        v.foldWith(this).map(p => if (p.isEmpty) k else s"$k.$p")
      )
  }

  private def declarations(style: String): List[(String, String)] =
    style
      .split(';')
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)
      .map { d =>
        val i = d.indexOf(':')
        if (i < 0) d -> "" else d.take(i).trim -> d.drop(i + 1).trim
      }

  /** One node per line, attributes sorted, a class list and a style as sets,
    * whitespace collapsed: what a browser shows does not depend on any of it.
    */
  def canonical(root: Element): String = {
    val sb = new StringBuilder
    def attrs(e: Element): String =
      e.attributes.asScala.toList
        .map(a =>
          a.getKey -> (a.getKey match
            case "class" =>
              a.getValue
                .split("\\s+")
                .filter(_.nonEmpty)
                .sorted
                .distinct
                .mkString(" ")
            case "style" =>
              declarations(a.getValue).sorted
                .map((k, v) => s"$k: $v")
                .mkString("; ")
            case _ => a.getValue)
        )
        .filterNot((k, v) => (k == "class" || k == "style") && v.isEmpty)
        .sortBy(_._1)
        .map((k, v) => s""" $k="$v"""")
        .mkString
    def line(depth: Int, s: String): Unit = {
      val _ = sb.append("  " * depth).append(s).append('\n')
    }
    def collapsed(s: String) = s.replaceAll("\\s+", " ").trim
    def walk(n: Node, depth: Int): Unit = n match
      case e: Element =>
        line(depth, s"<${e.tagName}${attrs(e)}>")
        e.childNodes.asScala.foreach(walk(_, depth + 1))
      case t: TextNode =>
        val s = collapsed(t.getWholeText)
        if (s.nonEmpty) line(depth, s"\"$s\"")
      case d: DataNode =>
        val s = collapsed(d.getWholeData)
        if (s.nonEmpty) line(depth, s"data \"$s\"")
      case _ => ()
    walk(root, 0)
    sb.toString
  }
}
