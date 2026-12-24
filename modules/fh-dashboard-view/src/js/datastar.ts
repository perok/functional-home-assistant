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
 * `replaceState`: this is view state, not navigation. Back should leave the
 * dashboard, not step back through tab clicks. The exception is `__history`,
 * which a variable declared `.inHistory()` carries, the page's `popups` among them:
 * each value is a history entry, so Back steps to the previous one and then to
 * the dashboard; the shell posts the entry Back moves to (a held Back, below),
 * and the server shows what it names. A value the URL already names is not
 * pushed, because Back or Forward put it there; that is all that tells the two
 * apart.
 *
 * An empty value cannot tell "cleared" from "never initialised" — Datastar
 * creates a signal as `""` the moment an expression reads one — so a mirror
 * that runs before its seed drops the param until the seed lands.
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
    const stop = effect(() => {
      // A mirror of the page a navigation left writes nothing more: its
      // dashboard's ids can be the new page's too (`fhUrlReset`).
      if (mine !== generation) return
      const [key, raw, declared] = rx() as [string, unknown, string?]
      const shownValue = raw == null ? "" : String(raw)
      const value = shownValue === declared ? "" : shownValue
      if (held !== key) {
        if (held !== null) release(held)
        held = key
        mirrors.set(key, (mirrors.get(key) ?? 0) + 1)
        if (mods.has("history")) historyKeys.add(key)
      }
      wanted.set(key, { value, history: mods.has("history") })
      if (!back) write(key)
    })
    return () => {
      stop()
      if (held !== null && mine === generation) release(held)
    }
  },
})

const mirrors = new Map<string, number>()
const historyKeys = new Set<string>()
let generation = 0

/** What each param should say, written or not: a held Back defers the write. */
const wanted = new Map<string, { value: string; history: boolean }>()

function write(key: string) {
  const w = wanted.get(key)
  if (!w) return
  if (w.history && w.value !== "" && !shown(key, w.value)) pushParam(key, w.value)
  else setParam(key, w.value)
  if (!mirrors.has(key)) wanted.delete(key)
}

function writeAll() {
  for (const key of [...wanted.keys()]) write(key)
}

/**
 * A Back or Forward within the dashboard, held where the browser can hold one
 * (the Navigation API's `precommitHandler`): the URL stays until the server
 * answers the entry's post, as a tap's choice waits for its commit (ADR 0005).
 * The answer is `_back` echoing the post's token: the history commit's, or a
 * opening's, which answers a Back whose post or commit no stream carried. The Back lands if the page then shows what the entry names, and is
 * cancelled if not, as when a press overtook it. A failed post cancels it.
 *
 * Elsewhere Back moves the URL first and `PageShell.backCall` posts after it; a
 * press that overtakes that Back while the stream is down leaves the URL
 * behind the page (#806). If that ever matters there, the fix is a mirror that
 * compares the URL with the committed values on every opening.
 *
 * While a Back is held no mirror writes: a `replaceState` would cancel it, and
 * a commit would land in the entry it is leaving.
 */
let back: { ask: string; dest: URL; settled: boolean; done: (ok: boolean) => void } | null =
  null
let asks = 0

window.fhHolds = "navigation" in window && "NavigationPrecommitController" in window

if (window.fhHolds)
  navigation.addEventListener("navigate", (e) => {
    if (
      e.navigationType !== "traverse" ||
      !e.destination.sameDocument ||
      !e.canIntercept ||
      !e.cancelable
    )
      return
    const dest = new URL(e.destination.url)
    // Another dashboard's entry: `PageShell.backCall` navigates there once it moved.
    if (dest.pathname !== location.pathname) return
    const ask = `${Date.now().toString(36)}.${++asks}`
    e.signal.addEventListener("abort", () => {
      if (back?.ask !== ask) return
      back = null
      writeAll()
    })
    e.intercept({
      precommitHandler: () =>
        new Promise<void>((resolve, reject) => {
          back = {
            ask,
            dest,
            settled: false,
            done: (ok) => (ok ? resolve() : reject(new DOMException("refused", "AbortError"))),
          }
          mergePatch({ _backAsk: ask })
          window.dispatchEvent(new CustomEvent("fh-back", { detail: dest.search }))
        }),
      handler: async () => {
        if (back?.ask === ask) back = null
        writeAll()
        syncQuery()
      },
    })
  })

window.fhBackAnswered = (answer) => {
  const b = back
  if (!b || b.settled || !String(answer).split(" ").includes(b.ask)) return
  b.settled = true
  // After the frame's mirrors have recorded what it committed.
  void Promise.resolve().then(() => {
    const lands = [...wanted].every(
      ([key, w]) => w.value === (b.dest.searchParams.get(key) ?? ""),
    )
    if (!lands) {
      back = null
      writeAll()
    }
    b.done(lands)
  })
}

document.addEventListener("datastar-fetch", (e: Event) => {
  const detail = (e as CustomEvent).detail
  const b = back
  if (
    !b ||
    b.settled ||
    (detail?.type !== "error" && detail?.type !== "retries-failed") ||
    !detail?.el?.hasAttribute?.("data-on:fh-back__window")
  )
    return
  b.settled = true
  back = null
  writeAll()
  b.done(false)
})

/** A navigation's start (`fhLeave`): the leaving page's mirrors let go of the
 * URL without writing, since a release would drop a param from the NEW URL,
 * and the target's URL is pushed as its own entry unless Back moved to it.
 */
window.fhUrlReset = (url, push) => {
  generation++
  mirrors.clear()
  historyKeys.clear()
  firstPush.clear()
  wanted.clear()
  back?.done(false)
  back = null
  if (push) history.pushState({ fhPushed: true }, "", url)
  syncQuery()
}

/** `_query` (`PageWire.QuerySignal`) is the URL's query, carried on the stream so a
 * session the server forgot takes its URL variables from the URL. A committed
 * signal cannot stand in: after a Back no browser could hold, the URL leads it
 * until the server's commit lands, and a commit lost with a dropped stream
 * never does.
 */
function syncQuery() {
  // Untracked: a mirror's effect calls this, and `mergePatch` reads the old
  // value, so each mirror would re-run on Back and push its stale value again.
  startPeeking()
  try {
    mergePatch({ _query: location.search })
  } finally {
    stopPeeking()
  }
}

window.addEventListener("popstate", syncQuery)

function release(key: string) {
  const left = (mirrors.get(key) ?? 1) - 1
  if (left > 0) {
    mirrors.set(key, left)
    return
  }
  mirrors.delete(key)
  wanted.set(key, { value: "", history: false })
  if (!back) write(key)
}

function withParam(key: string, value: string): URL {
  const url = new URL(location.href)
  if (value === "") url.searchParams.delete(key)
  else url.searchParams.set(key, value)
  return url
}

// `history.state` carried over: it marks an entry `pushParam` made, and a tab
// switch inside the popup must not erase that.
function setParam(key: string, value: string) {
  firstPush.delete(key)
  history.replaceState(history.state, "", withParam(key, value))
  syncQuery()
}

/** On an entry `pushParam` made, naming this value. A page that LOADS with a
 * popup open (a shared link, a refresh of an entry it did not make) fails the
 * first half, so the popup still gets a dashboard entry beneath it and a close,
 * which is always `history.back()`, never leaves the dashboard.
 *
 * The mark is the mirror's, not a key's: two history variables share entries,
 * and a change to one must not strip the other's param from its own.
 */
function shown(key: string, value: string): boolean {
  return (
    history.state?.fhPushed === true &&
    new URL(location.href).searchParams.get(key) === value
  )
}

/** On an entry it did not make, every history param leaves that entry, and
 * the push keeps them all, so a link naming two is one entry above the
 * dashboard. That push waits a microtask: Datastar applies a scan's
 * attributes in one pass, and a mirror applied later in it is a history key
 * the strip must already know.
 */
function pushParam(key: string, value: string) {
  if (history.state?.fhPushed === true) {
    history.pushState({ fhPushed: true }, "", withParam(key, value))
    syncQuery()
    return
  }
  if (firstPush.size === 0) void Promise.resolve().then(flushFirstPush)
  firstPush.set(key, value)
}

const firstPush = new Map<string, string>()

function flushFirstPush() {
  const under = new URL(location.href)
  const next = new URL(location.href)
  for (const k of historyKeys) under.searchParams.delete(k)
  for (const [k, v] of firstPush) next.searchParams.set(k, v)
  firstPush.clear()
  history.replaceState(history.state, "", under)
  history.pushState({ fhPushed: true }, "", next)
  syncQuery()
}
