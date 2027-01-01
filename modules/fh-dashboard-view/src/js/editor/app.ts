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
import { catalogue, type Kept, type Looks } from "./catalogue"
import { cardPanel, type Can, type Pane, type Put, type Written } from "./card"
import { part, tree } from "./dom"
import type { FhEditor } from "./element"
import { pklHighlighting } from "./highlight"
import { languageServer, type LspState } from "./lsp"
import type { FromPreview, ToPreview } from "./messages"

/** A file of the workspace, and when it was last saved. */
type Source = { name: string; path: string; kind: string; changed: number }

/** What there is to edit and to look at (`p.editor.files`). */
type Listing = { files: Source[]; home: string; pages: string[]; languageServer: string | null }

/** What the server says of the draft (`p.editor.build`). */
type Told = { draft: string; built: number; site: BuildError | null; text: BuildError | null; cards: Looks }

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

// As told last. The WebSocket ctor ignores <base href>.
let lspAt: string | null = null
const wsUrl = () => new URL(lspAt!, base).href.replace(/^http/, "ws")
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
  view = new EditorView({ parent: host, state: stateOf("", EditorView.editable.of(false)) })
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
  const file = await command<{ text: string }>("open", { file: name })
  return file && stateOf(file.text, []).doc
}

/** What makes `to` of `from`, without what they begin and end with alike, so that the cursor stays. */
function difference(from: Text, to: Text) {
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
  view.dispatch({ changes: difference(view.state.doc, disk) })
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
    const text = (await command<{ text: string }>("open", { file: f.name }))?.text
    if (opening !== f) return
    if (text === undefined) { setMsg("could not load " + f.name); return }
    const left = stateOf(text, help ? help.client.plugin("file://" + encodeURI(f.path), "pkl") : [])
    file = { name: f.name, saved: left.doc, left }
  }
  // CodeMirror throws where a message closes in another state than it opened in.
  const messages = view.dom.querySelectorAll<HTMLElement>(".cm-dialog-close")
  if (messages.length) {
    messages.forEach((close) => close.click())
    await new Promise((closed) => setTimeout(closed))
    if (opening !== f) return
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
  const saved = await command<{ now: string } | { changed: boolean; used: boolean }>(
    "save", { file: file.name, text: doc.toString(), replaces: file.saved.toString() })
  if (!saved) { setMsg("save failed"); return }
  if ("now" in saved) {
    // The next save is over what is there now, unless that moves again.
    file.saved = stateOf(saved.now, []).doc
    mark(file)
    setMsg("not saved: " + file.name + " was changed elsewhere since. Save again to replace that with yours")
    return
  }
  file.saved = doc
  mark(file)
  draftText()
  tellBuild()
  // Saving a file no dashboard reads is allowed (you may be writing it before
  // the key that names it), but silence would read as "it is live" — which it
  // is not until site.pkl imports it.
  // `changed: false` means the bytes already matched, so nothing was written
  // and no reload was triggered. "saved ✓" would claim an edit that did not
  // happen — which matters most right after an undo back to the original.
  setMsg(saved.changed === false
    ? "no change — the instance already has these bytes"
    : saved.used === false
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
// the editor alone, at an address the card is told.
const previewSel = part<HTMLSelectElement>("fh-preview-slug")
const previewFrame = part<HTMLIFrameElement>("fh-preview-frame")
const previewLink = part<HTMLAnchorElement>("fh-preview-link")
let draft: string | null = null

function loadPreview() {
  if (!draft || !previewSel.value) return
  // Off the page first: the one before would see its islands go, and reload over this.
  const before = previewFrame.previousElementSibling!
  previewFrame.remove()
  previewLink.href = previewFrame.src = `${base.pathname}${draft}/d/${previewSel.value}`
  before.after(previewFrame)
}
previewSel.addEventListener("change", () => { card.forget(); loadPreview() })

async function tellDraft(told: Told | { error: string }) {
  if (!("draft" in told)) { setMsg("this page has no preview: the server could not open one"); return }
  siteError = told.site
  draftError = told.text
  tellBuild()
  cards.looked(told.cards)
  built = told.built
  const other = told.draft !== draft
  waiting = waiting.filter(({ number, done }) => {
    if (!other && number > built) return true
    done(!other && !draftError)
    return false
  })
  if (!other) return
  // Another than before knows nothing of what is unsaved.
  draft = told.draft
  drafted = "{}"
  sent = Promise.resolve(0)
  await draftText()
  loadPreview()
  void cards.refresh()
}

let drafted: string | null = "{}"
// The number of the text sent last, none where it did not get there.
let sent: Promise<number | null> = Promise.resolve(0)
// That of the text the draft was built with last, and who waits for a later one.
let built = 0
let waiting: { number: number; done: (builds: boolean) => void }[] = []

/** Shows what is unsaved. Not at each letter: half of an edit does not build. */
async function draftText() {
  if (!draft) return null
  if (current && view) current.left = view.state
  const files = Object.fromEntries([...unsaved].map(([name, file]) => [name, file.left.doc.toString()]))
  const texts = JSON.stringify(files)
  // On its way is not there yet: what asks next would be answered of the text before.
  if (texts === drafted) return sent
  drafted = texts
  sent = command<{ number: number }>("write", { files }).then((wrote) => {
    if (!wrote && drafted === texts) drafted = null
    return wrote?.number ?? null
  })
  return sent
}

/** By the card that shows the editor now. */
const command = <T>(name: string, input: object) =>
  ((tree.getRootNode() as ShadowRoot).host as FhEditor).command<T>(name, input)
const change = async (name: string, input: object) => (await command<Put>(name, input)) ?? {}
const written = (slug: string, node: string, built: number) => command<Written>("pick", { slug, node, built })

const toPreview = (message: ToPreview) => previewFrame.contentWindow?.postMessage(message, location.origin)
const cards = catalogue({ ask: () => command<Kept>("cards", {}), status: part("fh-status-cards") })
const card = cardPanel({
  toPreview,
  /** Once the preview has what is unsaved: whether that builds. */
  async drafted() {
    const number = await draftText()
    if (number === null) return false
    return built >= number ? !draftError : new Promise((done) => waiting.push({ number, done }))
  },
  built: () => built,
  written,
  shownAt: async (item) => (await command<{ card: string }>("find", item))?.card ?? null,
  pane: show,
  toLine: ({ file, line, text }) => void toPlace(file, line, text),
  async textOf(name) {
    if (view && current?.name === name) return view.state.doc.toString()
    const file = unsaved.get(name)
    if (file) return file.left.doc.toString()
    return (await onDisk(name))?.toString() ?? null
  },
  can: (text, item) => command<Can>("look", { text, item }),
  move: (text, item, to, where) => change("move", { text, item, to, where }),
  add: (text, to, where, card) => change("add", { text, to, where, card }),
  set: (text, item, which, arg) => change("set", { text, item, ...which, arg }),
  option: (text, item, name, takes) => change("option", { text, item, name, takes }),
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
  const place = await written(slug, nodeId, built)
  if (!place || !(await goToPlace(place.file, place.line, place.text))) setMsg("no line of these files makes this card")
}

// --- file list -------------------------------------------------------------
let files: Source[] = []
/** Also as one comes, goes or is saved while the editor is open. */
async function tellFiles(told: Listing | { error: string }) {
  if (!("files" in told)) { setMsg("could not load the file list: " + told.error); return }
  const before = files
  files = told.files
  lspAt = told.languageServer ?? lspAt
  list()
  listPages(told.pages, told.home)
  if (!begun) return begin(told)
  const changed = (of: Source[]) => of.find((f) => f.name === current?.name)?.changed
  if (changed(files) !== changed(before)) void refresh()
}

function list() {
  const list = part("fh-file-list")
  list.innerHTML = ""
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
  if (current) mark(current)
  listed().forEach((li) => li.classList.toggle("active", li.dataset.name === current?.name))
}

/** The pages being SERVED: keys in the entrypoint, not files. */
function listPages(pages: string[], home: string) {
  const at = previewSel.value
  previewSel.replaceChildren(...pages.map((path) => new Option(path, path)))
  previewSel.value = pages.includes(at) ? at : home
  if (previewSel.value !== at) loadPreview()
}

/** Once: what is open stays so while the page shows another. */
async function begin(told: Listing) {
  begun = true
  if (told.languageServer) help = languageServer(wsUrl, (state) => { statusLsp.textContent = LSP_SAYS[state] })
  else statusLsp.textContent = "no Pkl help on this server"
  if (shown) help?.open()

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

let shown = false
let begun = false

/** What the card in `root` has been told; of two cards, the one that shows the editor is heard. */
export function tell(root: ShadowRoot, told: string | null, listed: string | null) {
  if (!root.contains(tree)) return
  if (listed && listed !== heard.listed) void tellFiles(JSON.parse(listed))
  if (told && told !== heard.told) void tellDraft(JSON.parse(told))
  heard = { told, listed }
}
let heard: { told: string | null; listed: string | null } = { told: null, listed: null }

/** Shows the editor in `root`: from another, where a page shows two. */
export function on(root: ShadowRoot) {
  root.replaceChildren(tree)
  view?.setRoot(root)
  if (shown) return
  shown = true
  help?.open()
  if (begun) void refresh()
}

/** `root` has left the page. What is written stays, for when the editor is shown again. */
export function off(root: ShadowRoot) {
  if (!root.contains(tree)) return
  shown = false
  help?.close()
}
