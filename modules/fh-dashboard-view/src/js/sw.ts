// The service worker (ADR 0014). Two jobs: it keeps the immutable static trees
// (`/web/*`, `/assets/*`) cache-first, whose URLs carry a content hash, and it
// keeps the last copy of each page, shown when the server cannot be reached.
// Everything else passes through untouched: the `/sse/*` stream, whose resume
// cursor and heartbeat an answer from here would break, and every POST.
//
// Like `shell.ts`, no import or export: it runs as a CLASSIC script, and
// `fh-assert-self-contained` in vite.config.ts fails the build otherwise. It is
// emitted at the fixed name `sw.js`, at the root: an update is fetched at the
// registered URL, and the root gives it the whole app as its scope.

/// <reference lib="webworker" />

declare const self: ServiceWorkerGlobalScope

const Static = "fh-static"
const Pages = "fh-pages"

/** When an entry was stored, in epoch milliseconds, on the stored response. */
const StoredHeader = "Fh-Stored"

/** How long a page load may go unanswered before its copy is shown. */
const PatienceMs = 3_000
/** A copy younger than this is not fetched again. */
const FreshMs = 60_000
const StaticMs = 90 * 24 * 60 * 60 * 1000

/** Only a page has it: not the login, the editor or a failed build's page.
 * `PageShell.pageInto` writes both. */
const ConnCall = /fhConn\('([^']+)'\)/
const Answered = "_sse: 0, _storedAt: ''"

const plus = (resp: Response, headers: Record<string, string>) => {
  const all = new Headers(resp.headers)
  for (const [k, v] of Object.entries(headers)) all.set(k, v)
  return new Response(resp.body, { status: resp.status, headers: all })
}

const storedAt = (resp: Response) => Number(resp.headers.get(StoredHeader))

self.addEventListener("install", () => {
  void self.skipWaiting()
})

self.addEventListener("activate", (event) => {
  event.waitUntil(self.clients.claim())
})

const staticFile = async (req: Request): Promise<Response> => {
  const cache = await caches.open(Static)
  const hit = await cache.match(req)
  if (hit) return hit
  const resp = await fetch(req)
  if (resp.ok) void cache.put(req, plus(resp.clone(), { [StoredHeader]: `${Date.now()}` }))
  return resp
}

let swept = false

/** By age and not by "no copy names it": some files are named only inside
 * others, a stylesheet's fonts and the chart's chunk. One still in use is
 * fetched again, so this runs only once the server has answered. */
const sweepStatic = async () => {
  if (swept) return
  swept = true
  const cache = await caches.open(Static)
  for (const req of await cache.keys()) {
    const hit = await cache.match(req)
    if (hit && Date.now() - storedAt(hit) > StaticMs) await cache.delete(req)
  }
}

/** Counts the times the copies were deleted, so that a page asked for before a
 * logout is not stored after it. */
let cleared = 0

/** The files a page names in its own markup. */
const Named = /(?:src|href)="((?:web|assets)\/[^"]+)"/g

/** One copy per path, the newest; the last key is the page stored last. Its
 * files with it: a page fetched here, or loaded before the worker had control,
 * can name some this worker never saw. */
const store = async (url: string, server: Promise<Response>) => {
  const before = cleared
  const resp = await server
  if (resp.status !== 200 || resp.redirected || new URL(url).searchParams.has("edit")) return
  const html = await resp.text()
  if (!ConnCall.test(html)) return
  const pages = await caches.open(Pages)
  await pages.delete(url, { ignoreSearch: true })
  if (cleared !== before) return
  await pages.put(
    url,
    new Response(html, {
      headers: {
        "Content-Type": "text/html; charset=utf-8",
        [StoredHeader]: `${Date.now()}`,
      },
    }),
  )
  await Promise.all(
    Array.from(html.matchAll(Named), ([, path]) =>
      staticFile(new Request(new URL(path, self.registration.scope))),
    ),
  )
}

const refresh = async (url: string) => {
  const copy = await (await caches.open(Pages)).match(url)
  if (copy && Date.now() - storedAt(copy) < FreshMs) return
  await store(url, fetch(url))
}

/** `18:04`, with the date when that is not today. */
const age = (at: number) => {
  const then = new Date(at)
  const time = { hour: "2-digit", minute: "2-digit" } as const
  return then.toDateString() === new Date().toDateString()
    ? then.toLocaleTimeString([], time)
    : then.toLocaleString([], { day: "numeric", month: "short", ...time })
}

/** The copy as a page of its own. Under the `conn` it was stored with it could
 * share another open page's session; one the server does not know repaints
 * (`Server.adoptOrMint`). */
const revived = async (copy: Response) => {
  const html = await copy.text()
  const conn = ConnCall.exec(html)?.[1] ?? ""
  // Not `randomUUID`, which the oldest browsers we build for lack.
  const own = crypto.getRandomValues(new Uint32Array(4)).join("-")
  const shown = age(storedAt(copy)).replace(/['"&<>\\]/g, "")
  return new Response(
    html
      .replace(Answered, () => `_sse: 1, _storedAt: '${shown}'`)
      .split(conn)
      .join(own),
    { headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } },
  )
}

/** The copy of `url`, or a redirect to the nearest: the address must be the
 * copy's own, which its history and its stream go by. */
const copyFor = async (url: string): Promise<Response | undefined> => {
  const pages = await caches.open(Pages)
  const copy = await pages.match(url)
  if (copy) return revived(copy)
  const all = await pages.keys()
  const near = (await pages.keys(url, { ignoreSearch: true }))[0] ?? all[all.length - 1]
  if (!near) return
  patience.set(near.url, 0)
  return new Response(null, {
    status: 302,
    headers: { Location: near.url, "Cache-Control": "no-store" },
  })
}

/** The next load of a URL, where it is not to wait [[PatienceMs]]. One the server
 * ordered (`fhReload`) waits however long it takes: a copy would be told to
 * reload again. One [[copyFor]] redirected has waited already. */
const patience = new Map<string, number>()

const page = async (req: Request, server: Promise<Response>): Promise<Response> => {
  // 502 and 504 are a proxy's, with nothing behind it. Our own 503 is an answer.
  const unreachable = server.then(
    (r) => r.status === 502 || r.status === 504,
    () => true,
  )
  const late = new Promise<boolean>((done) => {
    const ms = patience.get(req.url) ?? PatienceMs
    patience.delete(req.url)
    if (ms !== Infinity) setTimeout(() => done(true), ms)
  })
  if (!(await Promise.race([unreachable, late]))) return server
  // A browser may refuse the storage; the server's answer is then still to come.
  return (await copyFor(req.url).catch(() => undefined)) ?? server
}

self.addEventListener("fetch", (event) => {
  const req = event.request
  const url = new URL(req.url)
  if (url.origin !== self.location.origin) return
  const path = url.pathname.slice(new URL(self.registration.scope).pathname.length)
  // A copy holds the home's state, so it goes with the login.
  if (path === "auth/logout" || path === "auth/login") {
    cleared++
    event.waitUntil(caches.delete(Pages))
    return
  }
  if (req.method !== "GET" || /^(edit|auth)(\/|$)/.test(path)) return
  if (req.mode === "navigate") {
    const server = fetch(req)
    const kept = store(
      req.url,
      server.then((r) => r.clone()),
    ).then(async () => {
      if ((await server).ok) await sweepStatic()
    })
    event.waitUntil(kept.catch(() => {}))
    event.respondWith(page(req, server))
  } else if (/^(web|assets)\//.test(path)) event.respondWith(staticFile(req))
})

self.addEventListener("message", (event) => {
  const { type, url } = event.data as { type: string; url: string }
  if (type === "reload") patience.set(url, Infinity)
  if (type === "store") event.waitUntil(refresh(url).catch(() => {}))
})

export {}
