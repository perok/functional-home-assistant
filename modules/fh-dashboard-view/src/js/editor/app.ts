// The dashboard editor front-end (CodeMirror 6 + @codemirror/lsp-client).
// Vite bundles it into one self-contained ES module: no import map and no CDN,
// with a single @codemirror/state instance because the bundler dedupes it.
import { Compartment, EditorState, type Extension, type Line, type Text } from "@codemirror/state"
import { EditorView, keymap, lineNumbers, highlightActiveLine } from "@codemirror/view"
import { defaultKeymap, history, historyKeymap, indentWithTab, undo, undoDepth } from "@codemirror/commands"
import { bracketMatching } from "@codemirror/language"
import { closeBrackets } from "@codemirror/autocomplete"
import { highlightSelectionMatches, search, searchKeymap } from "@codemirror/search"
import { type BuildError, buildMessages, lineOf, showPlaces } from "./build"
import { catalogue } from "./catalogue"
import { cardPanel, type Can, type Pane, type Put, type Written } from "./card"
import { part, tree } from "./dom"
import { pklHighlighting } from "./highlight"
import { languageServer, type LspState } from "./lsp"
import type { FromPreview, ToPreview } from "./messages"

/** A file of the workspace, as `edit/files` lists it. */
type Source = { name: string; path: string; kind: string }

/** `saved` is the text the server has; `left`, the editor as it was when another file was opened over unsaved text. */
type Opened = { name: string; saved: Text; left: EditorState }

type DumpRefresh =
  | { status: "unchanged" | "waiting" }
  | { status: "swapped"; backup?: string | null }
  | { status: "rejected"; errors: { slug: string; error: string }[] }


// The page has a <base href>, the ingress's where it is behind one.
const base = new URL(".", document.baseURI)

const statusFile = part("fh-status-file")
const statusMsg = part("fh-status-msg")
const setMsg = (m: string) => { statusMsg.textContent = m }

// --- the panes, where the page has room for one -------------------------------
const paneButtons = tree.querySelectorAll<HTMLElement>("#fh-bar [data-pane]")
function show(pane: Pane) {
  if (pane !== "text") draftText()
  part("fh-editor").dataset.shows = pane
  paneButtons.forEach((b) => b.setAttribute("aria-pressed", String(b.dataset.pane === pane)))
}
paneButtons.forEach((b) => b.addEventListener("click", () => show(b.dataset.pane as Pane)))

// Surface any runtime error on-screen (not just the console).
addEventListener("error", (e) => setMsg("JS error: " + (e.message || (e.error && e.error.message) || e.error)))
addEventListener("unhandledrejection", (e) => setMsg("error: " + ((e.reason && e.reason.message) || e.reason)))

// --- editor ----------------------------------------------------------------
const host = part("fh-editor-host")

const baseExt = [
  lineNumbers(), history(), highlightActiveLine(),
  bracketMatching(), closeBrackets(), search(), highlightSelectionMatches(),
  keymap.of([indentWithTab, ...defaultKeymap, ...searchKeymap, ...historyKeymap]),
  EditorView.updateListener.of((u) => {
    if (!u.docChanged || !current) return
    mark(current)
    if (!u.transactions.some((tr) => tr.isUserEvent("input.card"))) card.changed(current.name)
  }),
  EditorView.domEventHandlers({ blur: () => void draftText() }),
  buildMessages,
  EditorView.theme({ "&": { fontSize: "13px" } }, { dark: true }),
]

// The WebSocket ctor ignores <base href>.
const wsUrl = new URL("lsp/pkl", base).href.replace(/^http/, "ws")
const statusLsp = part("fh-status-lsp")
const LSP_SAYS: Record<LspState, string> = {
  starting: "Pkl help is starting…",
  ready: "Pkl help is on",
  lost: "Pkl help is lost, trying again…",
}
let help: ReturnType<typeof languageServer> | null = null

// Guarded: a broken editor must never blank the file tree / preview.
const coloursComp = new Compartment()
let colours: Extension = []
const stateOf = (doc: string, help: Extension) => EditorState.create({ doc, extensions: [baseExt, coloursComp.of(colours), help] })
let view: EditorView | null = null
try {
  view = new EditorView({ parent: host, state: stateOf("", []) })
} catch (err) { setMsg("editor init failed: " + (err as Error).message); console.error(err) }

pklHighlighting().then((loaded) => {
  colours = loaded
  view?.dispatch({ effects: coloursComp.reconfigure(colours) })
})

let current: Opened | null = null
const unsaved = new Map<string, Opened>()
const saveButton = part<HTMLButtonElement>("fh-save")
const listed = () => tree.querySelectorAll<HTMLElement>("#fh-file-list li")

function mark(file: Opened) {
  undoButton.disabled = !view || undoDepth(view.state) === 0
  const now = file === current && view ? view.state : file.left
  if (now.doc.eq(file.saved)) unsaved.delete(file.name)
  else unsaved.set(file.name, file)
  listed().forEach((li) => li.classList.toggle("unsaved", unsaved.has(li.dataset.name!)))
  const here = current !== null && unsaved.has(current.name)
  statusFile.classList.toggle("unsaved", here)
  saveButton.disabled = !here
}

addEventListener("beforeunload", (e) => { if (unsaved.size) e.preventDefault() })

/** The file as it is on the server's disk, or null where it cannot be had. */
async function onDisk(name: string) {
  const res = await fetch(base.pathname + "edit/file/" + name)
  return res.ok ? stateOf(await res.text(), []).doc : null
}

/** What makes `to` of `from`, without what they begin and end with alike, so that the cursor stays. */
function change(from: Text, to: Text) {
  const [a, b] = [from.toString(), to.toString()]
  const most = Math.min(a.length, b.length)
  let start = 0
  while (start < most && a[start] === b[start]) start++
  let end = 0
  while (end < most - start && a[a.length - 1 - end] === b[b.length - 1 - end]) end++
  return { from: start, to: a.length - end, insert: b.slice(start, b.length - end) }
}

/** Takes what was saved elsewhere since, unless what is here is unsaved. */
async function refresh() {
  const file = current
  if (!file || !view) return
  const disk = await onDisk(file.name)
  if (!disk || file !== current || unsaved.has(file.name) || disk.eq(file.saved)) return
  view.dispatch({ changes: change(view.state.doc, disk) })
  file.saved = view.state.doc
  mark(file)
}
addEventListener("focus", () => { if (tree.isConnected) void refresh() })

let opening: Source | null = null

async function openFile(f: Source) {
  if (!view) return
  opening = f
  let file = unsaved.get(f.name)
  if (!file) {
    const res = await fetch(base.pathname + "edit/file/" + f.name)
    const text = res.ok ? await res.text() : null
    if (opening !== f) return
    if (text === null) { setMsg("could not load " + f.name); return }
    const left = stateOf(text, help ? help.client.plugin("file://" + encodeURI(f.path), "pkl") : [])
    file = { name: f.name, saved: left.doc, left }
  }
  if (current) current.left = view.state
  current = file
  statusFile.textContent = f.name
  listed().forEach((li) => li.classList.toggle("active", li.dataset.name === f.name))
  setMsg("")
  view.setState(file.left)
  // It may have been left before the colours were loaded.
  view.dispatch({ effects: coloursComp.reconfigure(colours) })
  mark(file)
  showBuild()
  view.focus()
}

function goTo(line: Line) {
  view?.dispatch({ selection: { anchor: line.from }, effects: EditorView.scrollIntoView(line.from, { y: "center" }) })
}

/** To `text` in the file `name`, or to where it was; false where it is none of the files. */
async function goToPlace(name: string, line: number, text?: string) {
  if (!files.some((f) => f.name === name)) return false
  show("text")
  card.asText()
  return toPlace(name, line, text)
}

/** `goToPlace`, whatever is shown. */
async function toPlace(name: string, line: number, text?: string) {
  const file = files.find((f) => f.name === name)
  if (!file) return false
  if (current?.name !== name) await openFile(file)
  // It did not load, or another was opened meanwhile.
  if (!view || current?.name !== name) return true
  const doc = view.state.doc
  goTo(lineOf(doc, line, text) ?? doc.line(Math.min(line, doc.lines)))
  return true
}

// --- what is wrong with the site on disk, or with the text not yet there -----
let siteError: BuildError | null = null
let draftError: BuildError | null = null
let build: BuildError | null = null
const placesIn = (name: string) => build?.places.filter((p) => p.file === name) ?? []
const showBuild = () => { if (view && current) view.dispatch(showPlaces(placesIn(current.name))) }

const statusBuild = part("fh-status-build")
statusBuild.addEventListener("click", () => {
  const place = build?.places[0]
  if (place) goToPlace(place.file, place.line, place.quote?.text)
})

function tellBuild() {
  // Of what is saved the site's own word is to come.
  const unsavedError = unsaved.size ? draftError : null
  build = unsavedError ?? siteError
  const place = build?.places[0]
  statusBuild.hidden = !build
  statusBuild.title = build?.message ?? ""
  statusBuild.textContent = (unsavedError ? "The unsaved text" : "The site") + " does not compile" + (place ? ": " + place.file + ":" + place.line : "")
  showBuild()
}

async function save() {
  if (!current || !view) return
  const file = current
  const doc = view.state.doc
  setMsg("saving…")
  const body = JSON.stringify({ text: doc.toString(), replaces: file.saved.toString() })
  const res = await fetch(base.pathname + "edit/file/" + file.name, { method: "POST", body, headers: { "Content-Type": "application/json" } })
  if (res.status === 409) {
    // The next save is over what is there now, unless that moves again.
    file.saved = stateOf(await res.text(), []).doc
    mark(file)
    setMsg("not saved: " + file.name + " was changed elsewhere since. Save again to replace that with yours")
    return
  }
  if (!res.ok) { setMsg("save failed"); return }
  file.saved = doc
  mark(file)
  draftText()
  tellBuild()
  // Saving a file no dashboard reads is allowed (you may be writing it before
  // the key that names it), but silence would read as "it is live" — which it
  // is not until site.pkl imports it.
  const saved: { changed: boolean; used: boolean } | null = await res.json().catch(() => null)
  // `changed: false` means the bytes already matched, so nothing was written
  // and no reload was triggered. "saved ✓" would claim an edit that did not
  // happen — which matters most right after an undo back to the original.
  setMsg(saved && saved.changed === false
    ? "no change — the instance already has these bytes"
    : saved && saved.used === false
      ? "saved ✓ — but nothing in site.pkl reads this file yet"
      : "saved ✓")
  // The preview iframe repaints itself live via its SSE stream on reload.
}

saveButton.addEventListener("click", save)
window.addEventListener("keydown", (e) => {
  if (tree.isConnected && (e.metaKey || e.ctrlKey) && e.key === "s") { e.preventDefault(); save() }
})

// --- dump refresh ------------------------------------------------------------
// On-demand `POST system/dump/refresh`: re-fetch the entity dump from HA;
// the server swaps it in only if every dashboard still builds (validate-then-
// swap; the old dump is kept as a dated backup). Result lands in the status bar.
const dumpBtn = part<HTMLButtonElement>("fh-dump-refresh")
dumpBtn.addEventListener("click", async () => {
  dumpBtn.disabled = true
  setMsg("refreshing dump…")
  try {
    const res = await fetch(base.pathname + "system/dump/refresh", { method: "POST" })
    if (!res.ok) { setMsg("dump refresh -> " + res.status); return }
    const r: DumpRefresh = await res.json()
    if (r.status === "unchanged") setMsg("dump refresh: home unchanged")
    else if (r.status === "swapped") {
      setMsg("dump refreshed ✓" + (r.backup ? " (old kept as " + r.backup + ")" : ""))
      void cards.refresh()
    }
    else if (r.status === "rejected") setMsg("dump refresh rejected: " + r.errors.map((e) => e.slug + ": " + e.error).join(" | "))
    else if (r.status === "waiting") setMsg("dump refresh goes on; it waits for Home Assistant if that is starting. The log tells how it ended")
    else setMsg("dump refresh: unexpected response")
  } catch (e) {
    setMsg("dump refresh failed: " + (e as Error).message)
  } finally {
    dumpBtn.disabled = false
  }
})

// --- preview ---------------------------------------------------------------
// The site as it would be with what is unsaved: the server's for this page of
// the editor alone, under a name the card is told.
const previewSel = part<HTMLSelectElement>("fh-preview-slug")
const previewFrame = part<HTMLIFrameElement>("fh-preview-frame")
let draft: string | null = null
const draftUrl = () => base.pathname + "edit/draft/" + draft + "/"

function loadPreview() {
  if (!draft || !previewSel.value) return
  // Off the page first: the one before would see its islands go, and reload over this.
  const before = previewFrame.previousElementSibling!
  previewFrame.remove()
  previewFrame.src = draftUrl() + "d/" + previewSel.value
  before.after(previewFrame)
}
previewSel.addEventListener("change", () => { card.forget(); loadPreview() })

/** What the server says of the draft (`p.editor.build`). */
async function tellDraft(told: { draft: string; site: BuildError | null; text: BuildError | null } | { error: string }) {
  if (!("draft" in told)) { setMsg("this page has no preview: the server could not open one"); return }
  siteError = told.site
  draftError = told.text
  tellBuild()
  if (told.draft === draft) return
  // Another than before knows nothing of what is unsaved.
  draft = told.draft
  drafted = "{}"
  await draftText()
  loadPreview()
  void cards.refresh()
}

let drafted: string | null = "{}"
let sent: Promise<void> = Promise.resolve()
/** Shows what is unsaved. Not at each letter: half of an edit does not build. */
async function draftText() {
  if (!draft) return
  if (current && view) current.left = view.state
  const texts = JSON.stringify(Object.fromEntries([...unsaved].map(([name, file]) => [name, file.left.doc.toString()])))
  // On its way is not there yet: what asks next would be answered of the text before.
  if (texts === drafted) return sent
  drafted = texts
  sent = sent.then(async () => {
    const res = await fetch(draftUrl().slice(0, -1), { method: "PUT", body: texts, headers: { "Content-Type": "application/json" } })
    if (!res.ok) drafted = null
  }).catch(() => { drafted = null })
  return sent
}

const toPreview = (message: ToPreview) => previewFrame.contentWindow?.postMessage(message, location.origin)
const cards = catalogue({
  async kept() {
    const res = await fetch(draftUrl() + "catalogue/kept")
    return res.ok ? res.json() : null
  },
  async now() {
    const res = await fetch(draftUrl() + "catalogue")
    return res.ok ? res.json() : res.text()
  },
  status: part("fh-status-cards"),
})
const card = cardPanel({
  toPreview,
  /** Once the preview has what is unsaved: whether that builds. */
  async drafted() {
    await refresh()
    await draftText()
    const res = await fetch(draftUrl() + "settled")
    return res.ok && (await res.json()).builds
  },
  fromDraft: (path) => fetch(draftUrl() + path),
  pane: show,
  toLine: ({ file, line, text }) => void toPlace(file, line, text),
  async textOf(name) {
    if (view && current?.name === name) return view.state.doc.toString()
    const file = unsaved.get(name)
    if (file) return file.left.doc.toString()
    return (await onDisk(name))?.toString() ?? null
  },
  async can(text, item): Promise<Can | null> {
    const body = JSON.stringify({ text, item })
    const res = await fetch(base.pathname + "edit/card", { method: "POST", body, headers: { "Content-Type": "application/json" } })
    return res.ok ? res.json() : null
  },
  async move(text, item, to, where): Promise<Put> {
    const body = JSON.stringify({ text, item, to, where })
    const res = await fetch(base.pathname + "edit/card/move", { method: "POST", body, headers: { "Content-Type": "application/json" } })
    return res.ok ? res.json() : {}
  },
  async add(text, to, where, card): Promise<Put> {
    const body = JSON.stringify({ text, to, where, card })
    const res = await fetch(base.pathname + "edit/card/add", { method: "POST", body, headers: { "Content-Type": "application/json" } })
    return res.ok ? res.json() : {}
  },
  async set(text, item, which, arg): Promise<Put> {
    const body = JSON.stringify({ text, item, ...which, arg })
    const res = await fetch(base.pathname + "edit/card/set", { method: "POST", body, headers: { "Content-Type": "application/json" } })
    return res.ok ? res.json() : {}
  },
  async option(text, item, name, takes): Promise<Put> {
    const body = JSON.stringify({ text, item, name, takes })
    const res = await fetch(base.pathname + "edit/card/option", { method: "POST", body, headers: { "Content-Type": "application/json" } })
    return res.ok ? res.json() : {}
  },
  catalogue: cards,
  pages: () => [...previewSel.options].map((o) => ({ value: o.value, text: o.text })),
  async edit(name, text, { changes: made, item }) {
    const file = files.find((f) => f.name === name)
    if (file && current?.name !== name) await openFile(file)
    if (!view || current?.name !== name || view.state.doc.toString() !== text) return false
    const changes = view.state.changes(made)
    const at = item ? changes.apply(view.state.doc).line(item.line).from + item.column - 1 : made[0].from
    view.dispatch({
      changes,
      selection: { anchor: at },
      effects: EditorView.scrollIntoView(at, { y: "center" }),
      userEvent: "input.card",
    })
    return true
  },
})

const undoButton = part<HTMLButtonElement>("fh-undo")
undoButton.addEventListener("click", () => {
  if (view && undo(view)) void draftText()
})

const pickButton = part("fh-pick")
const tellPicking = () => {
  toPreview({ type: "fh-pick", on: pickButton.getAttribute("aria-pressed") === "true" })
  card.reshow()
}
pickButton.addEventListener("click", () => {
  pickButton.setAttribute("aria-pressed", String(pickButton.getAttribute("aria-pressed") !== "true"))
  card.forget()
  tellPicking()
})
previewFrame.addEventListener("load", tellPicking)

// A card picked or asked for in the preview (`overlay.ts`).
addEventListener("message", (e) => {
  if (e.source !== previewFrame.contentWindow) return
  const { type, slug, nodeId }: FromPreview = e.data
  if (type === "fh-picked") card.pick(slug, nodeId)
  else if (type === "fh-source") goToCard(slug, nodeId)
})

async function goToCard(slug: string, nodeId: string) {
  const res = await fetch(draftUrl() + "edit/node/" + slug + "/" + encodeURIComponent(nodeId) + "/source")
  const place: Written | null = res.ok ? await res.json() : null
  if (!place || !(await goToPlace(place.file, place.line, place.text))) setMsg("no line of these files makes this card")
}

// --- file list -------------------------------------------------------------
let files: Source[] = []
async function loadFiles(home: string) {
  try {
    const r = await fetch(base.pathname + "edit/files")
    if (!r.ok) { setMsg("GET edit/files -> " + r.status); return }
    files = await r.json()
  } catch (e) { setMsg("could not load file list: " + (e as Error).message); return }

  // The pages being SERVED. They are keys in the entrypoint, not files, so the
  // preview list comes from the runtime rather than from the file list.
  let paths: string[] = []
  try {
    const r = await fetch(base.pathname + "edit/dashboards")
    if (r.ok) paths = await r.json()
  } catch (e) { setMsg("could not load dashboard list: " + (e as Error).message) }

  const list = part("fh-file-list")
  list.innerHTML = ""
  previewSel.innerHTML = ""
  if (!files || !files.length) { setMsg("no sources returned by edit/files"); return }

  for (const f of files) {
    const li = document.createElement("li")
    li.textContent = f.name
    li.dataset.name = f.name
    // Dim what is not the entrypoint: the lib sources, PklProject, and the
    // modules the entrypoint imports.
    if (f.kind !== "entry") li.classList.add("aux")
    li.addEventListener("click", () => { show("text"); card.asText(); openFile(f) })
    list.appendChild(li)
  }
  for (const path of paths) {
    const opt = document.createElement("option")
    opt.value = path
    opt.textContent = path
    previewSel.appendChild(opt)
  }
  previewSel.value = home
  loadPreview()

  const params = new URLSearchParams(location.search)
  const wanted = params.get("file")
  const first =
    files.find((f) => f.name === wanted) ||
    files.find((f) => f.kind === "entry") ||
    files[0]
  if (first) await openFile(first)

  const line = parseInt(params.get("line") || "", 10)
  if (view && line > 0 && view.state.doc.lines >= line) goTo(view.state.doc.line(line))
}
/** Once: what is open stays so while the page shows another. */
async function begin() {
  const res = await fetch(base.pathname + "edit/about")
  if (!res.ok) { setMsg("GET edit/about -> " + res.status); return }
  const { home, lsp }: { home: string; lsp: boolean } = await res.json()
  if (lsp) help = languageServer(wsUrl, (state) => { statusLsp.textContent = LSP_SAYS[state] })
  else statusLsp.textContent = "no Pkl help on this server"
  if (shown) help?.open()
  await loadFiles(home)
}

let shown = false
let begun = false

/** `json` is what the card in `root` has been told; of two cards, the one that shows the editor is heard. */
export function tell(root: ShadowRoot, json: string | null) {
  if (json && root.contains(tree)) void tellDraft(JSON.parse(json))
}

/** Shows the editor in `root`: from another, where a page shows two. */
export function on(root: ShadowRoot) {
  root.replaceChildren(tree)
  view?.setRoot(root)
  if (shown) return
  shown = true
  if (!begun) void begin()
  else {
    help?.open()
    void refresh()
  }
  begun = true
}

/** `root` has left the page. What is written stays, for when the editor is shown again. */
export function off(root: ShadowRoot) {
  if (!root.contains(tree)) return
  shown = false
  help?.close()
}
