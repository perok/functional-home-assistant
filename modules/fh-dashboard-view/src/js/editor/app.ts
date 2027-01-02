// The dashboard editor front-end (CodeMirror 6 + @codemirror/lsp-client).
// Vite bundles it into one self-contained ES module: no import map and no CDN,
// with a single @codemirror/state instance because the bundler dedupes it.
import { type BuildError } from "./build"
import { catalogue, type Kept, type Looks } from "./catalogue"
import { cardPanel, type Can, type Pane, type Put, type Written } from "./card"
import { el, part, tree } from "./dom"
import { draft as serversDraft, type Told as DraftTold } from "./draft"
import type { FhEditor } from "./element"
import { fileUri, languageServer, type LspState } from "./lsp"
import type { FromPreview, ToPreview } from "./messages"
import { type Openable, type Saved, texts as openTexts } from "./texts"

/** A file of the workspace, when it was last saved, and whether the site reads it, once that is known. */
type Source = { name: string; path: string; kind: string; changed: number; used: boolean | null }

/** What there is to edit and to look at (`p.editor.files`). */
type Listing = { files: Source[]; home: string; pages: string[]; languageServer: string | null }

/** What the server says of the draft (`p.editor.build`). */
type Told = DraftTold & { site: BuildError | null; cards: Looks }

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
  if (pane !== "text") void draft.send()
  part("fh-editor").dataset.shows = pane
  paneButtons.forEach((b) => b.setAttribute("aria-pressed", String(b.dataset.pane === pane)))
}
paneButtons.forEach((b) => b.addEventListener("click", () => show(b.dataset.pane as Pane)))

// Surface any runtime error on-screen (not just the console).
addEventListener("error", (e) => setMsg("JS error: " + (e.message || (e.error && e.error.message) || e.error)))
addEventListener("unhandledrejection", (e) => setMsg("error: " + ((e.reason && e.reason.message) || e.reason)))

// --- the texts --------------------------------------------------------------
const statusLsp = part("fh-status-lsp")
const LSP_SAYS: Record<LspState, string> = {
  starting: "Pkl help is starting…",
  ready: "Pkl help is on",
  lost: "Pkl help is lost, trying again…",
  blocked: "Pkl help is blocked: the proxy in front of the add-on has to let WebSockets through",
  none: "no Pkl help on this server",
}
const definitionButton = part<HTMLButtonElement>("fh-definition")
const formatButton = part<HTMLButtonElement>("fh-format")
let formats = false
const help = languageServer(
  (state) => {
    statusLsp.textContent = LSP_SAYS[state]
    definitionButton.hidden = state !== "ready"
    formats = state === "ready" && help.formats
    tellTexts()
  },
  { display, say: setMsg },
)

const saveButton = part<HTMLButtonElement>("fh-save")
const undoButton = part<HTMLButtonElement>("fh-undo")

const texts = openTexts({
  host: part("fh-editor-host"),
  load: async (name) => (await command<{ text: string }>("open", { file: name }))?.text ?? null,
  help: help.plugin,
  say: setMsg,
  marked: tellTexts,
  opened: () => { setMsg(""); showBuild() },
  typed: (name) => card.changed(name),
  left: () => void draft.send(),
})

/** Which file is shown, and which have unsaved text. */
function tellTexts() {
  tree.querySelectorAll<HTMLElement>("#fh-files li").forEach((li) => {
    li.classList.toggle("unsaved", texts.isUnsaved(li.dataset.name!))
    li.classList.toggle("active", li.dataset.name === texts.shown)
  })
  const unsaved = texts.shown !== null && texts.isUnsaved(texts.shown)
  statusFile.textContent = texts.shown
  statusFile.classList.toggle("unsaved", unsaved)
  saveButton.disabled = !unsaved
  undoButton.disabled = !texts.canUndo
  part("fh-read-only").hidden = !texts.readOnly
  formatButton.hidden = !formats || texts.readOnly
}

addEventListener("beforeunload", (e) => { if (texts.anyUnsaved) e.preventDefault() })
addEventListener("focus", () => { if (tree.isConnected) void texts.refresh() })
undoButton.addEventListener("click", () => { if (texts.undo()) void draft.send() })
definitionButton.addEventListener("click", () => { if (texts.view) help.toDefinition(texts.view) })
formatButton.addEventListener("click", () => { if (texts.view) help.format(texts.view) })

/** To `text` in the file `name`, or to where it was; false where it is none of the files. */
async function goToPlace(name: string, line: number, text?: string) {
  if (!files.some((f) => f.name === name)) return false
  show("text")
  await card.asText()
  await toPlace(name, line, text)
  return true
}

/** `goToPlace`, whatever is shown. */
async function toPlace(name: string, line: number, text?: string) {
  // Where it did not load, or another was opened meanwhile, there is nowhere to go.
  if (await opened(name)) texts.goTo(line, text)
}

/** Shows the file `name`, if it is one of the files. */
async function opened(name: string) {
  const file = files.find((f) => f.name === name)
  if (file && texts.shown !== name) await texts.open(own(file))
  return texts.shown === name
}

const own = (file: Source): Openable => ({ name: file.name, uri: fileUri(file.path) })

/** The library's files and the dump, by the names an import has for them. The language server has unpacked
 *  them (pkls) or names what is inside the archive (`…@<version>.zip!/…`, pkl-lsp). */
const IN_PACKAGE = /\/(fh-dashboard|fh-home)@[^/]+\/([^@]+)$/

/** Shows the file at an address of the language server's, where it is one the editor can. */
async function display(uri: string) {
  const path = decodeURIComponent(uri).replace(/^file:\/\//, "")
  const mine = files.find((f) => f.path === path)
  const [, pkg, inside] = path.match(IN_PACKAGE) ?? []
  const file = mine ? own(mine) : pkg ? { name: `@${pkg}/${inside}`, uri, readOnly: true } : null
  if (!file) { setMsg("the editor does not open " + path.split("/").pop()); return null }
  show("text")
  await card.asText()
  if (texts.shown !== file.name) await texts.open(file)
  if (texts.shown !== file.name) return null
  if (file.readOnly && !library.some((f) => f.name === file.name)) {
    library.push(file)
    listLibrary()
  }
  return texts.view
}

// --- what is wrong with the site on disk, or with the text not yet there -----
let siteError: BuildError | null = null
let build: BuildError | null = null
const placesIn = (name: string) => build?.places.filter((p) => p.file === name) ?? []
const showBuild = () => { if (texts.shown) texts.places(placesIn(texts.shown)) }

const statusBuild = part("fh-status-build")
statusBuild.addEventListener("click", () => {
  const place = build?.places[0]
  if (place) goToPlace(place.file, place.line, place.quote?.text)
})

function tellBuild() {
  // Of what is saved the site's own word is to come.
  const unsavedError = texts.anyUnsaved ? draft.error : null
  build = unsavedError ?? siteError
  const place = build?.places[0]
  statusBuild.hidden = !build
  statusBuild.title = build?.message ?? ""
  statusBuild.textContent = (unsavedError ? "The unsaved text" : "The site") + " does not compile" + (place ? ": " + place.file + ":" + place.line : "")
  showBuild()
}

async function save() {
  const name = texts.shown
  if (!name) return
  if (texts.readOnly) { setMsg(name + " is the library's, and cannot be changed here"); return }
  setMsg("saving…")
  const saved = await texts.save((file) => command<Saved>("save", file))
  if (!saved) { setMsg("save failed"); return }
  if ("now" in saved) {
    setMsg("not saved: " + name + " was changed elsewhere since. Save again to replace that with yours")
    return
  }
  void draft.send()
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
const building = part("fh-building")
const draft = serversDraft(
  () => texts.unsaved(),
  (files) => command("write", { files }),
  (is) => { building.hidden = !is },
)

function loadPreview() {
  if (!draft.at || !previewSel.value) return
  // Off the page first: the one before would see its islands go, and reload over this.
  const before = previewFrame.previousElementSibling!
  previewFrame.remove()
  previewLink.href = previewFrame.src = `${base.pathname}${draft.at}/d/${previewSel.value}`
  before.after(previewFrame)
}
previewSel.addEventListener("change", () => { card.forget(); loadPreview() })

async function tellDraft(told: Told | { error: string }) {
  if (!("draft" in told)) { setMsg("this page has no preview: the server could not open one"); return }
  siteError = told.site
  const another = draft.told(told)
  tellBuild()
  cards.looked(told.cards)
  if (!(await another)) return
  loadPreview()
  void cards.refresh()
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
  drafted: draft.builds,
  built: () => draft.built,
  written,
  shownAt: async (item) => (await command<{ card: string }>("find", item))?.card ?? null,
  pane: show,
  toLine: ({ file, line, text }) => void toPlace(file, line, text),
  textOf: texts.of,
  can: (text, item) => command<Can>("look", { text, item }),
  move: (text, item, to, where) => change("move", { text, item, to, where }),
  add: (text, to, where, card) => change("add", { text, to, where, card }),
  set: (text, item, which, arg) => change("set", { text, item, ...which, arg }),
  option: (text, item, name, takes) => change("option", { text, item, name, takes }),
  catalogue: cards,
  pages: () => [...previewSel.options].map((o) => ({ value: o.value, text: o.text })),
  edit: async (name, text, { changes, item }) => (await opened(name)) && texts.edit(name, text, changes, item),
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

// From the preview (`overlay.ts`).
addEventListener("message", (e) => {
  if (e.source !== previewFrame.contentWindow) return
  const said: FromPreview = e.data
  // Not at its `load`, which waits for every picture: until told, a tap presses the card.
  if (said.type === "fh-here") tellPicking()
  else if (said.type === "fh-picked") card.pick(said.slug, said.nodeId)
  else if (said.type === "fh-source") goToCard(said.slug, said.nodeId)
})

async function goToCard(slug: string, nodeId: string) {
  const place = await written(slug, nodeId, draft.built)
  if (!place || !(await goToPlace(place.file, place.line, place.text))) setMsg("no line of these files makes this card")
}

// --- file list -------------------------------------------------------------
let files: Source[] = []
/** What was gone to of the library. */
const library: Openable[] = []

function fileItem(file: Openable, text: string) {
  const li = document.createElement("li")
  li.append(el("span", {}, text))
  li.title = li.dataset.name = file.name
  li.addEventListener("click", async () => { show("text"); await card.asText(); void texts.open(file) })
  return li
}

function listLibrary() {
  part("fh-library").hidden = !library.length
  part("fh-library-list").replaceChildren(...library.map((f) => fileItem(f, f.name.replace(/^@[^/]+\//, ""))))
  tellTexts()
}

/** Also as one comes, goes or is saved while the editor is open. */
async function tellFiles(told: Listing | { error: string }) {
  if (!("files" in told)) { setMsg("could not load the file list: " + told.error); return }
  const before = files
  files = told.files
  help.at(told.languageServer && new URL(told.languageServer, base).href.replace(/^http/, "ws"))
  list()
  listPages(told.pages, told.home)
  if (!begun) return begin()
  const changed = (of: Source[]) => of.find((f) => f.name === texts.shown)?.changed
  if (changed(files) !== changed(before)) void texts.refresh()
}

function list() {
  part("fh-file-list").replaceChildren(...files.map((f) => {
    const li = fileItem(own(f), f.name)
    if (f.used === false) {
      li.classList.add("unused")
      li.title += ": nothing in site.pkl reads it"
      li.append(el("small", {}, "not used"))
    }
    if (f.kind === "module" || f.kind === "lib") {
      const gone = el("button", { title: "Delete " + f.name, ariaLabel: "Delete " + f.name })
      gone.addEventListener("click", (e) => { e.stopPropagation(); void remove(f) })
      li.append(gone)
    }
    return li
  }))
  tellTexts()
}

async function remove({ name, used }: Source) {
  const unsaved = texts.isUnsaved(name) ? " What is not saved of it is lost." : ""
  if (!confirm((used === false ? `Delete ${name}?` : `Delete ${name}? site.pkl reads it, and may not compile without it.`) + unsaved)) return
  const gone = await command<{ kept: string }>("delete", { file: name })
  if (!gone) { setMsg("could not delete " + name); return }
  if (texts.shown === name) await texts.open(own(files.find((f) => f.kind === "entry") ?? files[0]))
  texts.forget(name)
  void draft.send()
  setMsg(`deleted ✓ (kept as ${gone.kept})`)
}

/** The pages being SERVED: keys in the entrypoint, not files. */
function listPages(pages: string[], home: string) {
  const at = previewSel.value
  previewSel.replaceChildren(...pages.map((path) => new Option(path, path)))
  previewSel.value = pages.includes(at) ? at : home
  if (previewSel.value !== at) loadPreview()
}

/** Once: what is open stays so while the page shows another. */
async function begin() {
  begun = true
  const params = new URLSearchParams(location.search)
  const wanted = params.get("file")
  const first =
    files.find((f) => f.name === wanted) ||
    files.find((f) => f.kind === "entry") ||
    files[0]
  if (first) await texts.open(own(first))

  const line = parseInt(params.get("line") || "", 10)
  if (line > 0) texts.goTo(line)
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

/** A phone's keyboard makes the page smaller, or it would lie over Save and the panes' names. */
function keyboardTakesRoom(on: boolean) {
  const viewport = document.querySelector<HTMLMetaElement>("meta[name=viewport]")
  if (viewport) viewport.content = viewport.content.replace(/, interactive-widget=.*|$/, on ? ", interactive-widget=resizes-content" : "")
}

/** Shows the editor in `root`: from another, where a page shows two. */
export function on(root: ShadowRoot) {
  root.replaceChildren(tree)
  texts.shownIn(root)
  if (shown) return
  shown = true
  help.open()
  keyboardTakesRoom(true)
  if (begun) void texts.refresh()
}

/** `root` has left the page. What is written stays, for when the editor is shown again. */
export function off(root: ShadowRoot) {
  if (!root.contains(tree)) return
  shown = false
  help.close()
  keyboardTakesRoom(false)
}
