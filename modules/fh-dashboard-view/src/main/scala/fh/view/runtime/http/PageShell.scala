package fh.view.runtime.http

import cats.effect.IO
import fh.view.model.{ClientModule, PagePath}
import fh.view.runtime.decide.VarKey
import fh.view.runtime.render.{Datastar, PageHead, Patch, Renderer, Send, Sink}
import fh.view.build.Site
import io.circe.Json
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`

import PageWire.*

/** The documents, as text: the shell around a dashboard's body, the error page
  * and the one for a slug nothing serves, and the head as a repaint patches it.
  */
private[runtime] object PageShell {

  /** Clears every pending ask when a non-200 arrived, whose body Datastar drops
    * unread, or a post never reached the server (`retries-failed`: a tap is
    * sent once), so no answer can come (ADR 0025). One rule on the shell, not
    * one per group. The stream's own failures (on `<body>`) are the banner's. A
    * dead stream does not clear them: it shows the banner, and the reconnect
    * restates every committed choice.
    *
    * `@setAll` peeks while it writes in the pinned bundle, so this neither
    * depends on every pending signal nor re-triggers itself. Busy signals are
    * not swept: the bundle clears them in a `finally`.
    */
  val PendingSweep: String =
    """data-on:datastar-fetch__document="(evt.detail.type === 'error' || evt.detail.type === 'retries-failed') && evt.detail.el !== document.body && @setAll('', {include:/__pending$/})""""

  val VarShellId: String = "fh-vars"

  /** Every ask's clear in one effect: pending signals are client-only, so the
    * shell can hold them for every declarer, shown or not. Per dashboard, so a
    * navigation replaces it; `init` runs as it arrives
    * ([[Navigated.landedShell]]).
    */
  def varShell(
      keys: Iterable[VarKey],
      init: Option[String] = None
  ): String = {
    // An empty `data-effect` is an error in the bundle.
    val effect =
      if (keys.isEmpty) ""
      else
        keys.toList
          .sortBy(_.committedSignal)
          .map(_.pendingClear)
          .mkString(" data-effect=\"", "; ", "\"")
    val onInit = init.fold("")(js => s""" data-init="${escapeHtml(js)}"""")
    s"""<div id="$VarShellId" style="display:none"$effect$onInit></div>"""
  }

  /** Where one part opened each variable a URL mirror compares to. */
  def initialSeeds(
      renderer: Renderer,
      initialValues: Map[VarKey, String]
  ): Map[VarKey, String] =
    renderer.vars.mirroredInitials.toList.map { key =>
      key -> initialValues
        .get(key)
        .orElse(renderer.vars.defaults(key))
        .getOrElse("")
    }.toMap

  /** Back and Forward to another dashboard's URL, once it has moved: a
    * navigation there that pushes nothing. Within the dashboard, [[backCall]].
    */
  val backAcrossCall: String =
    s"fhPath() === $$$PathSignal || " +
      s"fhNavigate(fhPath(), null, $$$ConnSignal, $$$NavSignal, true)"

  /** Back and Forward within the dashboard, which `datastar.ts` calls: the
    * entry's query is posted with the token the answer echoes.
    */
  val backCall: String =
    s"@post('sse/history' + evt.detail, {retryMaxCount: 0, headers: {'$BackHeader': $$$BackAskSignal, '$PathHeader': $$$PathSignal}})"

  /** `shell.ts`, inlined as a classic script: `fhConn` runs mid-body, so a
    * deferred module defines it too late. A missing resource fails hard —
    * without it a page looks fine and silently loses tab selection, session
    * handoff and scroll.
    */
  val ShellScript: String = FrontendAssets.content("shell")

  /** Datastar as the page loads it: the vendored bundle and our own attributes,
    * built into one module (`src/js/datastar.ts`).
    */
  val DatastarScript: String = FrontendAssets.url("datastar")

  /** Classic and inline for the same reason as [[ShellScript]]: it must run
    * before Datastar's deferred module.
    */
  val swRegisterCall: String =
    s"fhRegisterSw('${escapeJsString(PwaAssets.swUrl)}')"

  /** A separate `<script>` from the shell, so it still runs when the shell
    * failed to parse, and says so. The build guards this too
    * (`fh-assert-self-contained`); this catches what it cannot see.
    */
  def scrollCall(path: PagePath): String = {
    val id = escapeJsString(path.text)
    s"if(window.fhScroll)fhScroll('$id');" +
      "else console.error('fh: the page shell did not run \\u2014 tab selection, " +
      "session handoff and scroll restore are all disabled on this page')"
  }

  val TitleId: String = "fh-title"

  def titleTag(title: Option[String], slug: String): String =
    s"""<title id="$TitleId">${escapeHtml(title.getOrElse(slug))}</title>"""

  /** What [[Renderer.patchHash]] covers in the head: the `fhHead` call, the
    * elements replaced by id (styles, title, banners), and the `fhScripts`
    * call.
    */
  final case class Head(
      sheets: Option[Patch],
      elements: String,
      scripts: Option[Patch]
  )

  /** Over `leaving`, the page's head as a navigation finds it, only the parts
    * that differ; all of them where it is unknown.
    */
  def head(
      page: PageHead,
      slug: String,
      rewrite: String => String,
      leaving: Option[PageHead] = None
  ): Head = {
    val renderer = page.inner
    def moved[A](part: PageHead => A): Boolean =
      leaving.forall(part(_) != part(page))
    Head(
      Option.when(moved(p => headCall(p.inner, rewrite)))(
        Patch.Written(Datastar.script(headCall(renderer, rewrite)))
      ),
      page.styleTags.zipWithIndex.collect {
        case (tag, i) if moved(_.styleTags(i)) => tag
      }.mkString + titleTag(renderer.title, slug) +
        (if (moved(_.inner.bannersTag)) renderer.bannersTag else ""),
      Option.when(moved(_.scriptSet) || moved(_.modules))(
        Patch.Written(
          Datastar.script(importCalls(page.modules) + page.scriptSet)
        )
      )
    )
  }

  /** The whole [[head]], patched rather than reloaded so a slider mid-drag and
    * the scroll position survive.
    */
  def headPatches(
      page: PageHead,
      slug: String,
      rewrite: String => String
  ): Send = {
    val h = head(page, slug, rewrite)
    Send(html =
      h.sheets.toList ++ (Patch.Morph(h.elements) :: h.scripts.toList)
    )
  }

  // The browser runs a module once however often it is imported.
  private def importCalls(modules: List[ClientModule]): String =
    modules.map(m => s"import('./${FrontendAssets.url(m.entry)}');").mkString

  /** The page's module scripts, in the head so the browser has them early, and
    * in order: what a shown card needs is there when Datastar's module defines
    * its element. The paint waits for the two (`blocking`), or even from cache
    * most reloads paint between them, with the card's box empty; Firefox
    * ignores it. The rest waits for the page, or a popup nobody opened would
    * delay it.
    */
  def moduleTags(shown: Set[ClientModule], all: List[ClientModule]): String = {
    val (now, later) = all.partition(shown)
    val hold = if (now.isEmpty) "" else """ blocking="render""""
    val tags = (now.map(m => FrontendAssets.url(m.entry)) :+ DatastarScript)
      .map(src => s"""  <script type="module"$hold src="$src"></script>""")
    val rest = Option.when(later.nonEmpty)(
      s"  <script>addEventListener('load',()=>{${importCalls(later)}})</script>"
    )
    (tags ++ rest).mkString("\n")
  }

  /** `fhHead`: the theme's links and theme-color, as served. */
  def headCall(
      renderer: Renderer,
      rewrite: String => String
  ): String = {
    def hrefs(xs: List[String]) =
      Json.fromValues(xs.map(h => Json.fromString(rewrite(h)))).noSpaces
    val colors = Json.fromValues(
      renderer.themeColors.map((m, c) =>
        Json.arr(Json.fromString(m), Json.fromString(c))
      )
    )
    s"fhHead(${hrefs(renderer.stylesheets)}, ${hrefs(renderer.deferredStylesheets)}, ${colors.noSpaces});"
  }

  // Backslash first, or its own escapes are escaped.
  def escapeJsString(s: String): String =
    s.replace("\\", "\\\\").replace("'", "\\'")

  // Ampersand first, or the entities are double-escaped.
  def escapeHtml(s: String): String =
    s.replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&#39;")

  /** Not an empty 404, which Chrome replaces with its own error page. */
  def notServedPage(
      slug: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val baseHref = Server.ingressPrefixOf(req).fold("/")(p => s"$p/")
    val name = PageShell.escapeHtml(slug)
    NotFound(
      s"""<!doctype html>
         |<html>
         |<head>
         |  <meta charset="utf-8">
         |  <meta name="viewport" content="width=device-width, initial-scale=1">
         |  <base href="$baseHref">
         |  <title>No dashboard $name</title>
         |</head>
         |<body>
         |  <h1>No page '$name'</h1>
         |  <p><a href="./">Go to the home dashboard</a></p>
         |</body>
         |</html>""".stripMargin
    ).map(_.withContentType(`Content-Type`(MediaType.text.html)))
  }

  /** A self-contained page for a slug whose build failed: no theme, session or
    * cursor. It reloads when [[Server.recoverStream]] says the fix landed.
    */
  def errorPage(
      slug: String,
      message: String,
      req: Request[IO]
  ): IO[Response[IO]] = {
    val baseHref = Server.ingressPrefixOf(req).fold("/")(p => s"$p/")
    val title = PageShell.escapeHtml(slug)
    val body =
      s"""<!doctype html>
         |<html>
         |<head>
         |  <meta charset="utf-8">
         |  <meta name="viewport" content="width=device-width, initial-scale=1">
         |  <base href="$baseHref">
         |  <title>Dashboard $title</title>
         |  <script type="module" src="${PageShell.DatastarScript}"></script>
         |</head>
         |<body data-init="@get('sse/dashboard/$slug/recover', ${PageWire.SseRetry})">
         |  <div data-signals="{${PageWire.ReloadSignal}: false}"
         |       data-effect="$$${PageWire.ReloadSignal} && window.location.reload()">
         |    <h1>Island $title failed to build</h1>
         |    <pre>${PageShell.escapeHtml(message)}</pre>
         |    <p>Fix the source in the editor — the dashboard reloads automatically.</p>
         |    <p><a href="edit/file/${Site.EntryFile}">Edit ${Site.EntryFile}</a></p>
         |  </div>
         |</body>
         |</html>""".stripMargin
    Ok(body).map(_.withContentType(`Content-Type`(MediaType.text.html)))
  }

  /** The document shell around the body. Every app URL is relative to the
    * emitted `<base href>` (`/`, or the ingress prefix), so fragments arriving
    * later need no per-connection rewriting.
    */
  def pageInto(
      out: Sink,
      path: PagePath,
      // Its last island, which names the page and is what `/edit` opens.
      slug: String,
      bodyInto: Sink => Unit,
      // [[PageShell.moduleTags]].
      moduleTags: String,
      themeColorTags: String,
      bannersTag: String,
      stylesheets: List[String],
      deferredStylesheets: List[String],
      scripts: List[String],
      inlineScripts: List[String],
      title: Option[String],
      ingressPrefix: Option[String],
      restore: PageWire.Restore,
      editMode: Boolean,
      haDown: Boolean,
      // Seeded ahead of the body: a control seeding its own highlight could
      // only name the declared value, and would mirror it into the URL over
      // the viewer's choice until connect.
      committed: Map[VarKey, String],
      // Each initial transform's value, which its URL mirror leaves off.
      initialValues: Map[VarKey, String],
      // As the browser asked for it, and those it can navigate to by repaint.
      url: String,
      navigable: Json
  ): Unit = {
    // Inline card and theme scripts are emitted verbatim (authored source, not user
    // input); as classic scripts they run before the deferred modules.
    // `onload=null` first: some browsers fire `onload` again after the swap.
    val links = (
      // `fhHead` adds after the anchor and replaces what is marked.
      List("""  <meta name="fh-sheets">""") ++
        stylesheets.map(href =>
          s"""  <link rel="stylesheet" href="$href" data-fh-head>"""
        ) ++
        deferredStylesheets.map(href =>
          s"""  <link rel="preload" as="style" href="$href" onload="this.onload=null;this.rel='stylesheet'" data-fh-head>
             |  <noscript><link rel="stylesheet" href="$href"></noscript>""".stripMargin
        ) ++
        scripts
          .map(src => s"""  <script type="module" src="$src"></script>""") ++
        inlineScripts.map(js => s"""  <script>$js</script>""")
    ).mkString("\n")
    val baseHref = ingressPrefix.fold("/")(p => s"$p/")
    val pageTitle = PageShell.titleTag(title, slug)
    val editAssets =
      if (!editMode) ""
      else
        s"""<link rel="stylesheet" href="edit/overlay.css">
           |<script>window.__FH_EDIT__={"slug":"$slug","base":"$baseHref"};</script>
           |<script src="${FrontendAssets.url(
            "overlay"
          )}"></script>""".stripMargin
    // Two banners, separately sourced: HA down is the server's fact
    // (`healthy`, pushed as a signal); the SSE transport down only the client
    // can see, through [[PageWire.StreamEvent]] (not `datastar-fetch`, which
    // fires for every fetch — see the re-dispatch in `shell.ts`). A dead
    // transport freezes `haDown`, so the HA banner waits on `$_sse == 0`
    // (`theme.pkl`'s `offlineBanners`).
    // 2 = gave up, 1 = trying, 0 = fine. A copy is trying until it is
    // answered: a server that never answers at all fails nothing.
    val sseState =
      "evt.detail.type === 'retries-failed' ? 2 : " +
        "(evt.detail.type === 'retrying' || evt.detail.type === 'error' || " +
        s"$$${PageWire.StoredAtSignal}) ? 1 : 0"
    // 2 latches: any later event classifies as 0, and a `finished` in the same
    // debounce window swallowed the failure before it painted. Only a reload
    // gets out, which is all that reconnects once retries are exhausted.
    val sseLatched = s"$$${PageWire.SseSignal} >= 2 ? 2 : ($sseState)"
    // Inline, or the banners flash before the deferred module runs; and not
    // in CSS, because `data-show` only clears the inline `display`.
    val hidden = """style="display:none""""
    // Debounced so a visibility refetch or the outgoing page of a reload does
    // not flash "Reconnecting…". The pinned parser wants `__debounce.600ms`;
    // the docs' `.debounce_600ms` silently becomes part of the event name.
    val sseEvent = s"${PageWire.StreamEvent}__document__debounce.600ms"
    val fromHistory =
      s"""
         |     data-on:popstate__window="${PageShell.backAcrossCall}"
         |     data-on:fh-back__window="${PageShell.backCall}"""".stripMargin
    val varSeed = committed.toList
      .sortBy(_._1.committedSignal)
      .map { (key, v) =>
        s", ${key.committedSignal}: '${PageShell.escapeHtml(PageShell.escapeJsString(v))}', ${key.pendingSignal}: ''"
      }
      .mkString + initialValues.toList
      .sortBy(_._1.initialValueSignal)
      .map { (key, v) =>
        s", ${key.initialValueSignal}: '${PageShell.escapeHtml(PageShell.escapeJsString(v))}'"
      }
      .mkString
    val varClear = "\n  " + PageShell.varShell(committed.keys)
    // `bannersTag` arrives with the theme's class rules applied.
    val connBanner =
      s"""<div data-signals="{${PageWire.HaDownSignal}: $haDown, ${PageWire.SseSignal}: 0, ${PageWire.StoredAtSignal}: '', ${PageWire.ToastSignal}: '', ${PageWire.ToastAtSignal}: 0, ${PageWire.ReloadSignal}: false, ${PageWire.BackSignal}: '', ${PageWire.BackAskSignal}: '', ${PageWire.ConnSignal}: '${PageShell
          .escapeJsString(restore.conn)}', ${PageWire.PathSignal}: '${PageShell
          .escapeHtml(
            PageShell.escapeJsString(url)
          )}', ${PageWire.PathAskSignal}: '', ${PageWire.NavSignal}: ${PageShell
          .escapeHtml(
            navigable.noSpaces
          )}$varSeed}"
         |     data-effect="$$${PageWire.ReloadSignal} && fhReload($$${PageWire.ReloadSignal})"$fromHistory
         |     data-on-signal-patch-filter="{include:/^${PageWire.ToastSignal}$$/}"
         |     data-on-signal-patch="$$${PageWire.ToastSignal} && (fhToast($$${PageWire.ToastSignal}, $$${PageWire.ToastAtSignal}), $$${PageWire.ToastAtSignal} = 0, $$${PageWire.ToastSignal} = '')"
         |     data-on:$sseEvent="$$${PageWire.SseSignal} = $sseLatched">
         |  <div $hidden ${PageShell.PendingSweep}></div>
         |  <div $hidden data-on:${PageWire.StreamEvent}__document="evt.detail.type.startsWith('datastar-patch') && ($$${PageWire.StoredAtSignal} = '')"></div>
         |  <div $hidden data-effect="fhBackAnswered($$${PageWire.BackSignal})"></div>$varClear
         |$bannersTag
         |</div>""".stripMargin
    val _ = out.append(s"""<!doctype html>
       |<html lang="en">
       |<head>
       |  <meta charset="utf-8">
       |  <meta name="viewport" content="width=device-width, initial-scale=1">
       |  $themeColorTags
       |  <base href="$baseHref">
       |  <link rel="manifest" href="${PwaAssets.manifestUrl}">
       |  <link rel="icon" href="icon-192.png">
       |  $pageTitle
       |  <script>${PageShell.ShellScript}</script>
       |  <script>${PageShell.swRegisterCall}</script>
       |$links
       |$moduleTags
       |</head>
       |<body data-init="@get('sse/dashboard/${path.text}/patch${restore.query}', ${PageWire.SseRetry})">
       |<script>fhConn('${PageShell.escapeJsString(restore.conn)}')</script>
       |$connBanner
       |""".stripMargin)
    bodyInto(out)
    val _ = out.append(s"""
       |$editAssets
       |<script>${PageShell.scrollCall(path)}</script>
       |</body>
       |</html>
       |""".stripMargin)
  }
}
