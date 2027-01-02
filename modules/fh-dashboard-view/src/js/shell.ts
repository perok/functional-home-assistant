// The page shell's own JavaScript: the helpers the server-rendered document
// needs before Datastar (a deferred module) has run. INLINED into the page head
// by `PageShell.page` — not linked — because `fhConn` is called from the middle of
// the body, so it cannot afford a deferred module or a second round trip.
//
// These names, the `prev` query parameter, and the sessionStorage
// keys are protocol shared with the backend; `PageWire.PrevConnParam` and
// `ServerRoutesSuite` pin the ones that matter from the other side.
//
// IMPORTS NOTHING, and must not: the bundle is emitted as an `es` chunk and is
// usable as a classic script only because rollup has no import to write into
// it. One shared module between this and `editor/overlay.ts` splits a chunk out
// and breaks both. `EditorSuite` guards it; see vite.config.ts.

declare global {
  interface Window {
    fhToast: (text: string, at?: number) => void
    fhConn: (id: string) => void
    fhScroll: () => void
    fhRegisterSw: (url: string) => void
    fhReload: (notice: string | boolean) => void
    fhScripts: (set: [string, string, () => unknown][]) => void
    fhPath: () => string
    fhNavigate: (
      path: string,
      evt: MouseEvent | null,
      conn: unknown,
      nav: unknown,
      back?: boolean,
    ) => boolean
    fhFollow: (evt: MouseEvent, conn: unknown, nav: unknown) => string
    fhLanded: () => void
    fhDragged: () => void
    fhPressed: () => void
    fhHead: (
      sheets: string[],
      deferred: string[],
      site: string,
      script: string,
      colors: [string, string][],
    ) => void
    fhBackAnswered?: (answer: unknown) => void
  }
}

/** What runs, by name and version: its undo. */
const installed = new Map<string, () => void>()

/**
 * Make the page run exactly the scripts of `set`, each `[name, version,
 * setup]`: each card's, then the theme's inline ones as `theme:<n>`. A setup
 * runs once per version, and what it returns is its undo, called when it leaves
 * the set, before anything new runs. The site's script file is one such call
 * (`SiteFiles.scriptSet`), so an edit never runs a second copy beside the first.
 */
window.fhScripts = (set) => {
  const attempt = (what: string, run: () => unknown) => {
    try {
      return run()
    } catch (e) {
      console.error(what, e)
    }
  }
  const all = set.map(([name, version, setup]) => ({ key: `${name}@${version}`, setup }))
  for (const [key, undo] of installed)
    if (!all.some((s) => s.key === key)) {
      attempt(`undoing script '${key}'`, undo)
      installed.delete(key)
    }
  for (const { key, setup } of all) {
    if (installed.has(key)) continue
    const undo = attempt(`script '${key}'`, setup)
    installed.set(key, typeof undo === "function" ? (undo as () => void) : () => {})
  }
}

/**
 * Hand this tab's PREVIOUS session id to the stream that is about to replace
 * it, and remember the new one for the next load.
 *
 * `sessionStorage` because it is the only storage with the lifetime wanted: per
 * TAB and surviving a reload. A cookie is per browser, so two tabs on one
 * dashboard would name the same predecessor and each would try to retire the
 * other's live session; `localStorage` is worse for the same reason.
 *
 * It rewrites the `data-init` URL rather than fetching anything, so the
 * retirement rides the connect the server was going to handle anyway — no extra
 * request on every page load. Safe to run at that point in the parse: `<body>`
 * exists (the tag is open), and Datastar is a deferred module, so the attribute
 * is final before anything reads it.
 *
 * Silent on failure by design. Private browsing and storage-partitioned embeds
 * can throw on `sessionStorage`, and the whole feature is an optimisation —
 * losing it means a superseded session waits out its adoption window, which is
 * what happened before this existed.
 */
window.fhConn = (id) => {
  try {
    // The editor's preview shares the editor's storage, so it has its own key
    // (ADR 0011, "A reload hands the session over").
    const preview = new URL(document.baseURI).pathname.includes("/provider/")
    const key = preview ? "fh.conn.preview" : "fh.conn"
    const previous = sessionStorage.getItem(key)
    sessionStorage.setItem(key, id)
    if (!previous || previous === id) return
    const body = document.body
    const init = body && body.getAttribute("data-init")
    if (!init) return
    const mine = "conn=" + encodeURIComponent(id)
    body.setAttribute(
      "data-init",
      init.replace(mine, mine + "&prev=" + encodeURIComponent(previous)),
    )
  } catch {
    /* storage unavailable — the session just waits out its adoption window */
  }
}

/**
 * Restore this page's scroll offset, and arrange to save it again when the
 * document goes away.
 *
 * Crossing to another page by a page load (or coming back to one) is a NEW
 * document: nothing on it survives that the server did not render, and scroll
 * is not something the server knows. A navigation by repaint saves and restores
 * the same key (`fhNavigate`, `fhLanded`). That left the
 * offset to the browser, and on this page the browser cannot help — a document
 * holding a streaming `fetch` (Datastar's SSE `@get`) is not back/forward-cache
 * eligible, so even a back button re-loads the document rather than restoring a
 * live one. Returning to a long dashboard therefore always landed at the top.
 *
 * `sessionStorage`, keyed by path, for the same reason `fhConn` uses it: per TAB
 * and surviving a load, so two tabs on one page do not drag each other
 * around. Deliberately NOT the URL mirror that carries the tab and the popup
 * (ADR 0005): those are the view a link should name, while an offset would
 * rewrite the URL on every scroll frame and make a shared link land somebody
 * else mid-page.
 *
 * `scrollRestoration='manual'` because the browser's own attempt is what this
 * replaces, not races: with `auto` it can re-apply its offset AFTER this runs,
 * and on the reload path that offset is 0.
 *
 * CALLED LAST IN `<body>`, and that is the whole reason there is no visible
 * jump: the body is server-rendered and the stylesheets are render-blocking, so
 * the document has its final height by the time the closing script runs, and
 * the offset is set before the first paint.
 */
let scrollKey = ""

const saveScroll = () => {
  try {
    if (scrollKey) sessionStorage.setItem(scrollKey, String(scrollY))
  } catch {
    /* nothing to do but land at the top next time */
  }
}

// A landing goes to the top when nothing was saved; a load stays where the
// browser put it.
const restoreScroll = (landing: boolean) => {
  scrollKey = "fh.scroll." + window.fhPath()
  try {
    const saved = Number(sessionStorage.getItem(scrollKey))
    if (saved > 0 || landing) scrollTo(0, saved > 0 ? saved : 0)
  } catch {
    /* storage unavailable — landing at the top is where we were */
  }
}

window.fhScroll = () => {
  try {
    history.scrollRestoration = "manual"
  } catch {
    /* the browser's own restore, which lands at the top here */
  }
  addEventListener("pagehide", saveScroll)
  restoreScroll(false)
}

/** The page's path under `<base href>`: `d/upstairs/bedroom`, or `` for the default. */
window.fhPath = () =>
  location.pathname.slice(new URL(document.baseURI).pathname.length)

/** Left to the browser: a new tab, or what another handler has taken. */
const notPlain = (evt: MouseEvent) =>
  evt.defaultPrevented || evt.button > 0 || evt.metaKey || evt.ctrlKey || evt.shiftKey || evt.altKey

const canRepaint = (path: string, conn: unknown, nav: unknown): boolean =>
  typeof conn === "string" && !!conn && Array.isArray(nav) && nav.includes(path)

/**
 * Every click on the page (`PageShell`): one on a link to a page of the site,
 * `<a href="d/…">`, whoever wrote it, is a navigation in place where that can be.
 * The browser follows any other link. What it answers is the page's ask, as for
 * `fhNavigate`: empty where the click goes to no page of the site in this tab.
 */
window.fhFollow = (evt, conn, nav) => {
  const link = (evt.target as Element).closest?.("a[href]")
  const path = link?.getAttribute("href") ?? ""
  if (!path.startsWith("d/") || link!.hasAttribute("target") || link!.hasAttribute("download") || notPlain(evt)) return ""
  if (canRepaint(path, conn, nav)) return window.fhNavigate(path, evt, conn, nav) ? path.slice(2) : ""
  haptic()
  return path.slice(2).split(/[?#]/)[0]
}

/**
 * To the page at `path`: repaint this one over the stream it has, when the
 * server said it can (`nav`, `PageWire.NavSignal`); else, or when the server says
 * no, load it. Called for a link (`fhFollow`), and by the click of a card that
 * cannot be one (`core/tap.pkl`).
 * `back` is Back or Forward to another dashboard: the URL already moved, so
 * nothing is pushed and the load is a reload.
 *
 * Every page with JS navigates by repaint. A per-device opt-out back to page
 * loads (a `localStorage` flag read here) is noted in #907 and not built.
 *
 * True when this page goes to `path`, by repaint or load: the click then sets
 * the page's ask (`core/tap.pkl`'s `navAskSig`). False for a click left to the
 * browser and one during another navigation.
 */
window.fhNavigate = (path, evt, conn, nav, back = false) => {
  if (evt && notPlain(evt)) return false
  evt?.preventDefault()
  if (evt) haptic()
  const query = back ? location.search : ""
  const load = () =>
    back ? location.reload() : location.assign(new URL(path, document.baseURI))
  // One at a time: a second landing would replace the first under its view
  // transition. The old page stays live until the landing (one event under Datastar's view transition,
  // `Patches.landing`), so a second click can come. Back has already moved
  // the URL, so it cannot wait and loads instead.
  if (navigating) {
    if (back) load()
    return back
  }
  if (!canRepaint(path, conn, nav)) {
    load()
    return true
  }
  // Going where it is.
  if (path === window.fhPath() && !back) return false
  navigating = true
  saveScroll()
  // Set before the post: the stream can deliver `fhLanded` before the post's
  // answer.
  const landed = new Promise<void>((done) => {
    landing = done
    setTimeout(() => landing === done && load(), LostMs)
  })
  void fetch(new URL("sse/navigate", document.baseURI), {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ conn, path, query, back }),
  })
    .then((r) => {
      if (r.status !== 204) throw r.status
      return landed
    })
    .then(
      () => void (navigating = false),
      () => load(),
    )
  return true
}

/** No `fhLanded` by then: the opening is lost, so the target is loaded. */
const LostMs = 10000

let navigating = false
/** The navigation waiting for its `fhLanded`. */
let landing: (() => void) | null = null

/** The new page is in, and the address its own (`datastar.ts`). */
window.fhLanded = () => {
  restoreScroll(true)
  const done = landing
  landing = null
  done?.()
}

/**
 * WORKAROUND for Datastar (v1.0.5): the patches
 * that arrive behind a landing, held until it is in. Datastar does not wait for
 * the view transition it starts, so it applies them to the page being left, and
 * the landing then replaces that page with its older values.
 *
 * Delete this once
 * `DatastarMorphContractSuite`'s "a patch overtakes the view-transition patch
 * before it" fails: `vendor/datastar/KNOWN-ISSUES.md` has the cause and a bug
 * report's text.
 */
let behind: unknown[] | null = null

const startViewTransition = document.startViewTransition?.bind(document)
if (startViewTransition)
  document.startViewTransition = (update) => {
    behind ??= []
    const transition = startViewTransition(update)
    // Rejected where the next one comes before this is drawn, as at a Back and
    // a Forward in one go. The page is right all the same, and nobody else asks.
    void transition.ready.catch(() => {})
    // Settles when the transition is skipped too, and after Datastar has set up
    // what the update put in.
    void transition.updateCallbackDone.catch(() => {}).then(release)
    return transition
  }

const release = () => {
  const held = behind ?? []
  behind = null
  for (const detail of held)
    document.dispatchEvent(new CustomEvent("datastar-fetch", { detail }))
}

document.addEventListener(
  "datastar-fetch",
  (e: Event) => {
    const { detail } = e as CustomEvent<{ type: string }>
    if (behind && detail.type.startsWith("datastar-patch")) {
      e.stopImmediatePropagation()
      behind.push(detail)
    }
  },
  // Capture: before Datastar's own listener on `document`.
  true,
)

/**
 * The page's links, theme-color and script, which `fhHead` owns: each carries
 * `data-fh-head`, after the `fh-sheets`
 * anchor, the site's own stylesheet last. A link already there is kept where it
 * is, since moving one re-applies it; a sheet in another order is added again.
 */
const headLinks = () =>
  Array.from(document.head.querySelectorAll<HTMLLinkElement>("link[data-fh-head]"))

const settled = (l: HTMLLinkElement): Promise<boolean> =>
  l.sheet
    ? Promise.resolve(true)
    : new Promise((done) => {
        l.addEventListener("load", () => done(true), { once: true })
        l.addEventListener("error", () => done(false), { once: true })
      })

/** `hrefs` in order after the anchor; the links it kept and those it added. */
const ensure = (hrefs: string[]) => {
  const anchor = document.head.querySelector('meta[name="fh-sheets"]')
  const have = new Map(headLinks().map((l) => [l.getAttribute("href"), l]))
  const kept = new Set<HTMLLinkElement>()
  const added: HTMLLinkElement[] = []
  let prev: Element | null = anchor
  for (const href of hrefs) {
    const old = have.get(href)
    if (
      old &&
      (!prev || prev.compareDocumentPosition(old) & Node.DOCUMENT_POSITION_FOLLOWING)
    ) {
      kept.add(old)
      prev = old
      continue
    }
    const l = document.createElement("link")
    l.rel = "stylesheet"
    l.href = href
    l.dataset.fhHead = ""
    if (prev) prev.after(l)
    else document.head.append(l)
    kept.add(l)
    added.push(l)
    prev = l
  }
  return { kept, added }
}

window.fhHead = (sheets, deferred, site, script, colors) => {
  const { kept, added } = ensure([...sheets, ...deferred, site])
  const stale = headLinks().filter((l) => !kept.has(l))
  // A new sheet is added in the old ones' styles, never in none: the first
  // visit to a dashboard with sheets of its own paints in the old ones until
  // they load.
  const waits = added.filter((l) => !deferred.includes(l.getAttribute("href") ?? ""))
  void Promise.all(waits.map(settled)).then(() => {
    for (const l of stale) l.remove()
  })
  const anchor = document.head.querySelector('meta[name="fh-sheets"]')
  for (const m of document.head.querySelectorAll('meta[name="theme-color"][data-fh-head]'))
    m.remove()
  for (const [media, content] of colors) {
    const m = document.createElement("meta")
    m.name = "theme-color"
    m.media = media
    m.content = content
    m.dataset.fhHead = ""
    if (anchor) anchor.before(m)
    else document.head.append(m)
  }
  const ran = document.head.querySelector("script[data-fh-head]")
  if (ran?.getAttribute("src") === script) return
  // A new element each time, or going back to a set that ran before does nothing.
  const s = document.createElement("script")
  s.src = script
  // In the order asked for, where two edits come close together.
  s.async = false
  s.dataset.fhHead = ""
  ran?.remove()
  document.head.append(s)
}

/**
 * Install the service worker, and keep checking for updates.
 *
 * Deliberately NOT a third-party helper (the PWA patterns library's `sw-shell` /
 * `pwa-install` components, which import this file and are v0.x) — a plain
 * `navigator.serviceWorker.register` is the whole mechanism:
 *
 * - It is a no-op in insecure contexts (`register` needs a secure origin, and
 *   `window.isSecureContext` is the cheap synchronous guard), so an HTTP-only
 *   LAN address still gets the install prompt — the manifest link, not the SW,
 *   is what drives installability.
 * - The worker takes over the current page (`skipWaiting` in its install + a
 *   call that activates it), so this load's later files and messages reach it.
 * - Re-registering with the same URL on every page load is the update check:
 *   the browser re-fetches the script (the route serves it no-cache), and on
 *   change installs the new worker, which then takes over on the NEXT load —
 *   nothing a page does here can un-install or downgrade a live worker, so a
 *   register failure must be silent.
 */
window.fhRegisterSw = (url) => {
  if (!window.isSecureContext) return
  const sw = navigator.serviceWorker
  if (!sw) return
  sw.register(url).catch(() => {})
}

/**
 * Stop the connection banners painting on a page that is already leaving.
 *
 * Navigating away aborts the SSE stream, which fires `error` on the OUTGOING
 * document — so the page the user is walking away from spends the rest of its
 * life claiming the dashboard is unreachable. The 600ms debounce on the banner's
 * own handler was meant to cover this and does not: it only buys 600ms, and a
 * cross-dashboard navigate on a phone routinely takes longer, so the flash the
 * debounce was supposed to hide is exactly what shows.
 *
 * A CSS class rather than a signal, because the fact is "this document is
 * done", not "the connection is fine" — the banner state stays truthful, it
 * just stops being painted. It also covers the case the signal cannot: a banner
 * that was ALREADY up when the user navigated away.
 *
 * `pagehide` (not `beforeunload`) because it is the event that fires for every
 * way out, bfcache included, and does not ask to be the one that blocks the
 * navigation.
 */
addEventListener("pagehide", () => {
  document.documentElement.classList.add("fh-leaving")
})

let toastTimer: ReturnType<typeof setTimeout> | undefined

/**
 * Toast a refused action as a transient bar.
 *
 * The LOOK is theme-owned (`.fh-toast` in each theme's `styles`); this owns
 * presence only. A later toast replaces an earlier one instead of stacking,
 * and each dismisses itself after ~4s, or when tapped.
 *
 * Exposed as `window.fhToast` because the SERVER is the caller now: a refused
 * action answers 200 patching `_toast`, and the `<body>`'s signal-patch handler
 * calls this with HA's own message. `showToast` stays the local name for the
 * one case a signal cannot reach — a response that is not 200 at all, whose
 * body Datastar never parses.
 */
function showToast(text: string): void {
  paintToast(text)
  if (toastTimer) clearTimeout(toastTimer)
  toastTimer = setTimeout(dropToast, 4000)
}

/** The late failures not yet tapped away, oldest first: shown one at a time,
 * and again once a passing toast is over. */
const keptToasts: string[] = []

function dropToast(): void {
  clearTimeout(toastTimer)
  toastTimer = undefined
  paintToast(keptToasts[0])
}

function paintToast(text: string | undefined): void {
  let el = document.querySelector<HTMLElement>(".fh-toast")
  if (text === undefined) {
    el?.remove()
    return
  }
  if (!el) {
    el = document.createElement("div")
    el.className = "fh-toast"
    el.setAttribute("role", "status")
    el.addEventListener("click", () => {
      if (!toastTimer) keptToasts.shift()
      dropToast()
    })
    document.body.appendChild(el)
  }
  el.textContent = text
}

/** `at`, when set, is the press a failure told late belongs to
 * (`PageWire.ToastAtSignal`). */
window.fhToast = (text, at) => {
  if (!at) return showToast(text)
  const time = new Date(at).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
  keptToasts.push(`The action you started at ${time} failed: ${text}`)
  dropToast()
}

const noticeKey = "fh.notice"

/**
 * Reload, and toast `notice` on the page that loads: the server's `_reload` is
 * `true` or the reason, which only this tab's storage can carry over, since the
 * new page is a new session and a URL param would land in history and links.
 */
window.fhReload = (notice) => {
  try {
    if (typeof notice === "string") sessionStorage.setItem(noticeKey, notice)
  } catch {
    /* storage unavailable — the reload still happens, unexplained */
  }
  // A load the server ordered, which `sw.ts` cannot see for itself.
  navigator.serviceWorker?.controller?.postMessage({
    reload: location.href.split("#")[0],
  })
  location.reload()
}

addEventListener("DOMContentLoaded", () => {
  try {
    const notice = sessionStorage.getItem(noticeKey)
    if (notice === null) return
    sessionStorage.removeItem(noticeKey)
    showToast(notice)
  } catch {
    /* storage unavailable */
  }
})

/**
 * Best effort: every action a person starts vibrates the phone. Inside Home
 * Assistant (ingress serves this page in a same-origin frame) it is the
 * frontend's own `haptic` event: the companion app answers natively, iOS
 * included, and the browser frontend only when the person's profile has
 * "Vibrate" on. Elsewhere `navigator.vibrate`, which only Android's browsers
 * have. HA's `light` pattern, 50 ms. Only under a user activation, which
 * outlives its tap by seconds; `dragged` is a drag starting, which is none yet
 * (activation comes at the finger's lift).
 */
const haptic = (dragged = false) => {
  if (!dragged && navigator.userActivation && !navigator.userActivation.isActive) return
  try {
    const ha = window.top
    if (ha && ha !== window && "hass" in (ha.document.querySelector("home-assistant") ?? {})) {
      ha.dispatchEvent(new (ha as unknown as typeof globalThis).CustomEvent("haptic", { detail: "light" }))
      return
    }
  } catch {
    /* another origin's frame: not Home Assistant's */
  }
  navigator.vibrate?.(50)
}

/**
 * A tap on a page painted before Datastar's module has run would be lost, so it
 * is held and made again once every handler is there. Only the last: more taps
 * are the same one repeated by someone who saw nothing happen. A link is let
 * through, since it works without a handler.
 */
let live = false
let early: MouseEvent | null = null
document.addEventListener(
  "click",
  (e: MouseEvent) => {
    if (live) return
    const on = (e.target as Element).closest?.("[data-on\\:click],a[href]")
    if (!on || on.matches("a[href]")) return
    e.preventDefault()
    e.stopImmediatePropagation()
    early = e
  },
  { capture: true },
)
document.addEventListener("datastar-ready", () => {
  live = true
  const at = early?.target as Element | undefined
  if (early && at?.isConnected) at.dispatchEvent(new MouseEvent("click", early))
  early = null
})

/** A card's own gesture: a slider's drag starting (`base/slider.pkl`). */
window.fhDragged = () => haptic(true)

/** A press that makes no Datastar action: the tap places it
 * (`felt`, `core/tap.pkl`). */
window.fhPressed = () => haptic()

/** Every Datastar action (a tap, a choice, a slider's commit); not the
 * stream, which is `<body>`'s, nor Back's post, which the activation of a tap
 * seconds before it would let through. A navigation is `fhNavigate`'s own
 * fetch. */
document.addEventListener("datastar-fetch", (e: Event) => {
  const detail = (e as CustomEvent<{ type: string; el: Element | null }>).detail
  if (detail?.type !== "started" || detail.el === document.body) return
  if (!detail.el?.hasAttribute("data-on:popstate__window")) haptic()
})

/**
 * The action-failure half of this page's Datastar fetch events. Datastar
 * dispatches a `datastar-fetch` CustomEvent on `document` for every fetch its
 * attributes make, `detail = {type, el, argsRaw}` (verified against the
 * vendored bundle: `(e,t,n) => p.dispatchEvent(new CustomEvent(K,
 * {detail:{type:e, el:t, argsRaw:n}}))`).
 *
 * This is the REMAINDER, not the main path: a refused action answers 200
 * carrying `_toast` with HA's own message, and `<body>`'s signal-patch handler
 * shows that. What lands here is a response that is not 200 at all — an auth
 * redirect, a route that is gone, a proxy in the way — where the bundle drops
 * the body unread (`if (E !== 200) { … return }`) and `argsRaw` carries only
 * `{status}`. So a status code is all this branch can ever say, which is
 * exactly right for the failures that have no message to give. A tap that
 * never reached the server at all is `retries-failed` (a tap is sent once,
 * `core/tap.pkl`'s `post`), and says so.
 *
 * The filter is the whole point. The persistent SSE stream is ALSO a Datastar
 * fetch (the `@get` on `<body>`), and ITS errors are already the `_sse` /
 * `haDown` banners' job — they arrive with `el` = `<body>`, which sits under no
 * `[data-on:click]` and carries no `data-fh-tap` (what a slider's commit, on
 * `change`, has), so this listener toasts only action failures. Without the
 * filter a stream outage would toast "Command failed" over the banner.
 */
document.addEventListener("datastar-fetch", (e: Event) => {
  const detail = (
    e as CustomEvent<{ type: string; el: Element | null; argsRaw: { status: string } }>
  ).detail
  if (!detail || (detail.type !== "error" && detail.type !== "retries-failed")) return
  const el = detail.el
  // The escaped colon is load-bearing: `data-on:click` is not a valid CSS
  // selector as written, and `closest` throws a SyntaxError on it — which
  // killed this listener (and the toast with it) before it ever ran.
  if (!el || !el.closest("[data-on\\:click],[data-fh-tap]")) return
  showToast(
    detail.type === "error"
      ? "Command failed (" + detail.argsRaw.status + ")"
      : "Could not be sent",
  )
})

/**
 * What waits for a connection fails nothing and says nothing: a browser has six
 * for a server over plain HTTP, and each page open takes one for its stream.
 */
const StreamAnswersMs = 5_000
/** Past the server's own answer to a call that goes on (`Server.AnswerWindow`). */
const ActionAnswersMs = 15_000

const unanswered = new Map<Element, ReturnType<typeof setTimeout>>()
document.addEventListener("datastar-fetch", (e: Event) => {
  const { type, el } = (e as CustomEvent<{ type: string; el: Element | null }>).detail
  if (!el || el === document.body) return
  clearTimeout(unanswered.get(el))
  unanswered.delete(el)
  if (type !== "started") return
  unanswered.set(el, setTimeout(() => {
    unanswered.delete(el)
    showToast("No answer yet. Many open tabs of this server can be why")
  }, ActionAnswersMs))
})

/**
 * The connection banner's half of the same split, as its own event.
 *
 * `datastar-fetch` fires for EVERY fetch on the page, but only one of them is
 * the SSE stream — the `data-init` `@get`, which fires from `<body>`, so
 * `el === document.body` is exactly it. The banner's handler is debounced (a
 * sub-second blip must never paint), and a debounce keeps only the LAST event
 * of its window: filtering inside that handler is too late, because an
 * action's fetch has already displaced the stream event it followed. So the
 * filter has to happen per-event, here, and the banner listens to a stream that
 * contains nothing else.
 *
 * That displacement was a real bug in both directions: a click the server
 * rejected raised "Reconnecting to the dashboard…" on a live connection, and a
 * stream frame arriving while a tap's POST was failing put the banner away
 * again — leaving nothing on screen to say the tap could not be answered.
 *
 * `detail` carries the fetch `type` and nothing else; classifying it is the
 * banner's job (`PageShell.page`), not this bridge's. One that nothing answers
 * is said to be retrying: every connect is sent a patch at once (ADR 0011).
 */
const tellStream = (type: string) =>
  document.dispatchEvent(new CustomEvent("fh-stream", { detail: { type } }))
let streamUnanswered: ReturnType<typeof setTimeout> | undefined
document.addEventListener("datastar-fetch", (e: Event) => {
  const detail = (e as CustomEvent<{ type: string; el: Element | null }>).detail
  if (!detail || detail.el !== document.body) return
  clearTimeout(streamUnanswered)
  if (detail.type === "started")
    streamUnanswered = setTimeout(() => tellStream("retrying"), StreamAnswersMs)
  tellStream(detail.type)
})

/**
 * The iOS half of "a dashboard does not zoom under a finger" (#306). The CSS
 * half — `html{touch-action:pan-x pan-y}` under `(pointer:coarse)`, in
 * `core/css.pkl` — is the whole fix everywhere else, and this is here because
 * WebKit does not apply `touch-action` to the page's own pinch zoom.
 *
 * These three are Safari's alone: no other engine fires a `GestureEvent`, so
 * nothing else ever reaches the listener. `gesturestart` is what current
 * WebKit needs; `gesturechange`/`gestureend` are for the versions that begin a
 * pinch anyway and would otherwise finish it. Registering them behind the same
 * coarse-pointer query the CSS uses keeps the two halves saying one thing — a
 * desktop keeps every zoom it has.
 *
 * Not `passive`, because preventing the default IS the point; the default
 * listener option would make the call a no-op with a console warning.
 */
if (matchMedia("(pointer: coarse)").matches) {
  for (const name of ["gesturestart", "gesturechange", "gestureend"]) {
    document.addEventListener(name, (e: Event) => e.preventDefault(), {
      passive: false,
    })
  }
}

export {}
