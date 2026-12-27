// The page's Datastar: the vendored bundle (`vendor/datastar/`, whose
// `datastar.js` names its version on the first line) plus this project's own
// attributes, built into ONE
// module. Datastar's docs recommend hosting the file yourself; bundling it
// here also means there is exactly one Datastar instance on the page, and that
// `build.target` in vite.config.ts lowers its syntax along with ours.
//
// Loaded as `<script type="module">` by `PageShell.pageInto`. Registering an
// attribute here, at module evaluation, puts it in Datastar's first scan of
// the document: the bundle queues every registration and applies them in one
// pass after a `setTimeout`.

import {
  attribute,
  effect,
  mergePatch,
  startPeeking,
  stopPeeking,
} from "./vendor/datastar/datastar.js"
import "./chart"
import "./tap"
import "./modal"

/**
 * `data-fh-url="['<param>', $signal, '<declared>']"` (or `data-fh-url:<name>`): mirror one piece of view
 * state into the page URL without navigating, for as long as the element is in
 * the document (ADR 0005). An empty value drops the param, and so does the
 * optional declared one — a node variable's own, which no param already means —
 * so a URL names only what a viewer changed; so does the last
 * element for that param leaving (issue #411): a closed popup takes its tab
 * bars and window choosers with it, and nothing else would ever clear what they
 * wrote.
 *
 * A hand-rolled `data-query-string`, which is a Datastar Pro plugin we do not
 * have. Signals stay the LIVE carrier (what reaches the server on a reconnect
 * and on every action); the URL is their mirror, for the two things a signal
 * cannot do: survive a refresh, and stay unique per document.
 *
 * View state, not navigation, so Back should leave the dashboard, not step back
 * through tab clicks. The exception is `__history`, which a variable declared
 * `.inHistory()` carries, the page's `popups` among them. A mirror only records
 * what its param should say; `settle` brings the browser's history in line.
 *
 * An empty value cannot tell "cleared" from "never initialised" — Datastar
 * creates a signal as `""` the moment an expression reads one.
 *
 * Counted per param, not per element: a morph that replaces a host can add the
 * new element before it removes the old one.
 */
attribute({
  name: "fh-url",
  // A key only keeps attribute names unique: a node declaring two variables
  // mirrors each from its own `data-fh-url:<name>`.
  requirement: { key: "allowed", value: "must" },
  returnsValue: true,
  apply({ rx, mods }) {
    let held: string | null = null
    const mine = generation
    // A mirror of the page a navigation left records nothing more: its
    // dashboard's ids can be the new page's too (`fhUrlReset`).
    const left = () => mine !== generation && !(held !== null && keeps(held))
    const stop = effect(() => {
      if (left()) return
      const [key, raw, declared] = rx() as [string, unknown, string?]
      const shown = raw == null ? "" : String(raw)
      if (held !== key) {
        if (held !== null) release(held)
        held = key
        mirrors.set(key, (mirrors.get(key) ?? 0) + 1)
      }
      wanted.set(key, { value: shown === declared ? "" : shown, history: mods.has("history") })
      dirty = true
    })
    return () => {
      stop()
      if (held !== null && !left()) release(held)
    }
  },
})

const mirrors = new Map<string, number>()
let generation = 0
/** What the params of the parts the last navigation kept start with. */
let kept: string[] = []
const keeps = (key: string) => kept.some((prefix) => key.startsWith(prefix))

/** What each param should say. One whose last mirror left says nothing, and is
 * dropped from here once the URL does not name it. */
const wanted = new Map<string, { value: string; history: boolean }>()

/** Something recorded since the last `settle`. */
let dirty = false

function release(key: string) {
  const left = (mirrors.get(key) ?? 1) - 1
  if (left > 0) {
    mirrors.set(key, left)
    return
  }
  mirrors.delete(key)
  wanted.set(key, { value: "", history: wanted.get(key)?.history ?? false })
  dirty = true
}

/** The values of the history variables shown: what an entry of its own is for. */
const viewNow = () =>
  JSON.stringify(
    [...wanted].flatMap(([k, w]) => (w.history && w.value !== "" ? [[k, w.value]] : [])).sort(),
  )

const Bare = "[]"

/** The views from the dashboard's first entry up to this one, this one's last.
 * None on an entry `settle` has not seen: a load, a link. */
const viewsHere = () => (history.state as { fhViews?: string[] } | null)?.fhViews

/** The URL with each recorded param as it should be; every other one stays. */
function wantedUrl(bare = false): URL {
  const url = new URL(location.href)
  for (const [key, w] of wanted)
    if (w.value === "" || (bare && w.history)) url.searchParams.delete(key)
    else if (url.searchParams.get(key) !== w.value) url.searchParams.set(key, w.value)
  return url
}

/**
 * Makes the browser's entry the one for what the page shows (ADR 0005): this
 * entry rewritten where the view is the same, the entry the viewer came from
 * where the view is one of those beneath, else a new one above. A page that
 * loaded with a history value set gets the bare dashboard beneath it, so Back
 * never has to leave the dashboard to get there.
 *
 * Nothing while a Back or a `jump` is under way, which a write would cancel or
 * land in the wrong entry, nor while the page is on its way to another
 * dashboard: each calls this again when it ends.
 */
function settle(mayJump = true) {
  if (back || jump !== null || away || location.pathname !== here) return
  dirty = false
  const view = viewNow()
  const views = viewsHere()
  const url = wantedUrl()
  if (!views) {
    history.replaceState({ fhViews: [Bare] }, "", wantedUrl(true))
    if (view !== Bare) push([Bare, view], url)
  } else {
    const down = views.length - 1 - views.lastIndexOf(view)
    if (down === 0) {
      if (url.href !== location.href) history.replaceState(history.state, "", url)
    } else if (down < views.length && mayJump) goDown(down)
    else push([...views, view], url)
  }
  for (const key of [...wanted.keys()])
    if (!mirrors.has(key) && jump === null) wanted.delete(key)
  syncQuery()
}

const push = (fhViews: string[], url: URL) => history.pushState({ fhViews }, "", url)

/** Once per batch, at its end: its element patches can bring or take a
 * popup's mirrors before `popups` itself is committed, and an entry for the
 * step between is one Back would stop at. Every batch ends with the cursor or
 * a commit (`PageWire.commitFrames`). */
document.addEventListener("datastar-fetch", (e: Event) => {
  const { type, argsRaw } = (e as CustomEvent<{ type: string; argsRaw?: { signals?: string } }>).detail
  if (type === "datastar-patch-signals" && /"_(cursor|var_)/.test(argsRaw?.signals ?? ""))
    queueMicrotask(() => dirty && settle())
})
document.addEventListener("datastar-ready", () => queueMicrotask(settle))

/** Our own going back, which is no viewer's Back, so never posted: the timer that
 * ends it if the browser never does. */
let jump: number | null = null

/**
 * Goes back `n` entries, by count, which every browser can (ADR 0005). It is
 * asynchronous: `popstate` says it landed, and wherever that is, `settle` goes on
 * from there.
 *
 * `history.go` says nothing when it does nothing, so the timer is for that: the
 * view then gets an entry of its own. `fhViews` says what was beneath this entry
 * when it was made, not what this tab still has:
 *
 * - A tab can hold the state without all the entries beneath it, and a count past
 *   the first is ignored. So is one a browser throttles.
 * - An embedded page (an iframe) adds entries of its own to the same history, so
 *   the count lands short, inside it, where this page hears nothing.
 *
 * A jump that lands after the timer counts as a viewer's Back.
 */
function goDown(n: number) {
  jump = window.setTimeout(() => endJump() && settle(false), 1000)
  history.go(-n)
}

function endJump(): boolean {
  if (jump === null) return false
  clearTimeout(jump)
  jump = null
  return true
}

/**
 * A viewer's Back or Forward within the dashboard: the entry's query is posted
 * (`PageShell.backCall`) with a token, and the answer is `_back` echoing it: the
 * history commit's, or an opening's, which answers a Back whose post or commit
 * no stream carried. Until then nothing is settled.
 */
let back: string | null = null
let asks = 0

function endBack() {
  back = null
  settle()
}

window.addEventListener("popstate", () => {
  syncQuery()
  // Another dashboard's entry: `PageShell.backCall` navigates there.
  if (away || location.pathname !== here) return
  if (endJump()) return settle()
  back = `${Date.now().toString(36)}.${++asks}`
  mergePatch({ _backAsk: back })
  window.dispatchEvent(new CustomEvent("fh-back", { detail: location.search }))
})

window.fhBackAnswered = (answer) => {
  const ask = back
  if (!ask || !String(answer).split(" ").includes(ask)) return
  // After the frame's mirrors have recorded what it committed.
  queueMicrotask(() => back === ask && endBack())
}

document.addEventListener("datastar-fetch", (e: Event) => {
  const detail = (e as CustomEvent).detail
  if (
    back &&
    (detail?.type === "error" || detail?.type === "retries-failed") &&
    detail?.el?.hasAttribute?.("data-on:fh-back__window")
  )
    endBack()
})

/** The dashboard whose entries `settle` writes. */
let here = location.pathname
/** Between a navigation's start and its landing. */
let away = false

/** A navigation's start (`fhLeave`): the leaving page's mirrors let go of the
 * URL without writing, since a release would drop a param from the NEW URL,
 * and the target's URL is pushed as its own entry unless Back moved to it. What
 * the page keeps of itself goes on, its params in the new URL too.
 */
window.fhUrlReset = (url, push, prefixes) => {
  generation++
  kept = prefixes
  away = true
  for (const m of [mirrors, wanted])
    for (const key of [...m.keys()]) if (!keeps(key)) m.delete(key)
  for (const [key, value] of new URLSearchParams(location.search))
    if (keeps(key)) url.searchParams.set(key, value)
  endJump()
  back = null
  if (push) history.pushState(null, "", url)
  syncQuery()
}

/** Its landing. The opening behind it settles, once it has committed. */
window.fhUrlLanded = () => {
  here = location.pathname
  away = false
}

/** `_query` (`PageWire.QuerySignal`) is the URL's query, carried on the stream so a
 * session the server forgot takes its history variables from the URL. A committed
 * signal cannot stand in: after a Back no browser could hold, the URL leads it
 * until the server's commit lands, and a commit lost with a dropped stream
 * never does.
 */
function syncQuery() {
  // Untracked: `fhBackAnswered`'s effect can reach this, and `mergePatch` reads
  // the old value.
  startPeeking()
  try {
    mergePatch({ _query: location.search })
  } finally {
    stopPeeking()
  }
}
