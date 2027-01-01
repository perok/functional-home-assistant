// The dashboard editor front-end (CodeMirror 6 + @codemirror/lsp-client).
// Source lives here and vite bundles it into resources/editor/app.js — one
// self-contained ES module, no import map and no CDN, with a single
// @codemirror/state instance because the bundler dedupes it.
import { EditorState, Compartment } from "@codemirror/state"
import { EditorView, keymap, lineNumbers, highlightActiveLine } from "@codemirror/view"
import { defaultKeymap, history, historyKeymap, indentWithTab } from "@codemirror/commands"
import { bracketMatching } from "@codemirror/language"
import { closeBrackets } from "@codemirror/autocomplete"
import { highlightSelectionMatches, search, searchKeymap } from "@codemirror/search"
import { buildMessages, lineOf, listen, showPlaces } from "./build.ts"
import { cardPanel } from "./card.ts"
import { pklHighlighting } from "./highlight.ts"
import { languageServer } from "./lsp.ts"

const cfg = JSON.parse(document.getElementById("fh-editor-config").textContent)

const statusFile = document.getElementById("fh-status-file")
const statusMsg = document.getElementById("fh-status-msg")
const setMsg = (m) => { statusMsg.textContent = m }

// --- the panes, where the page has room for one -------------------------------
const paneButtons = document.querySelectorAll("#fh-bar [data-pane]")
function show(pane) {
  if (pane !== "text") draftText()
  document.getElementById("fh-editor").dataset.shows = pane
  paneButtons.forEach((b) => b.setAttribute("aria-pressed", String(b.dataset.pane === pane)))
}
paneButtons.forEach((b) => b.addEventListener("click", () => show(b.dataset.pane)))

// Surface any runtime error on-screen (not just the console).
addEventListener("error", (e) => setMsg("JS error: " + (e.message || (e.error && e.error.message) || e.error)))
addEventListener("unhandledrejection", (e) => setMsg("error: " + ((e.reason && e.reason.message) || e.reason)))

// --- editor ----------------------------------------------------------------
const host = document.getElementById("fh-editor-host")

const baseExt = [
  lineNumbers(), history(), highlightActiveLine(),
  bracketMatching(), closeBrackets(), search(), highlightSelectionMatches(),
  keymap.of([indentWithTab, ...defaultKeymap, ...searchKeymap, ...historyKeymap]),
  EditorView.updateListener.of((u) => {
    if (!u.docChanged || !current) return
    mark(current)
    if (!u.transactions.some((tr) => tr.isUserEvent("move.card"))) card.changed(current.name)
  }),
  EditorView.domEventHandlers({ blur: () => draftText() }),
  buildMessages,
  EditorView.theme({ "&": { fontSize: "13px" } }, { dark: true }),
]

// The WebSocket ctor ignores <base href>, so build the URL from location + the
// configured base.
const wsUrl = (location.protocol === "https:" ? "wss://" : "ws://") + location.host + cfg.basePath + "lsp/pkl"
const statusLsp = document.getElementById("fh-status-lsp")
const LSP_SAYS = {
  starting: "Pkl help is starting…",
  ready: "Pkl help is on",
  lost: "Pkl help is lost, trying again…",
}
const lspClient = cfg.lsp ? languageServer(wsUrl, (state) => { statusLsp.textContent = LSP_SAYS[state] }) : null
if (!lspClient) statusLsp.textContent = "no Pkl help on this server"

// Guarded: a broken editor must never blank the file tree / preview.
const coloursComp = new Compartment()
let colours = []
const stateOf = (doc, help) => EditorState.create({ doc, extensions: [baseExt, coloursComp.of(colours), help] })
let view = null
try {
  view = new EditorView({ parent: host, state: stateOf("", []) })
} catch (err) { setMsg("editor init failed: " + err.message); console.error(err) }

pklHighlighting().then((loaded) => {
  colours = loaded
  view?.dispatch({ effects: coloursComp.reconfigure(colours) })
})

// `saved` is the text the server has; `left`, the editor as it was when another
// file was opened over unsaved text.
let current = null
const unsaved = new Map()
const saveButton = document.getElementById("fh-save")

function mark(file) {
  const now = file === current ? view.state : file.left
  if (now.doc.eq(file.saved)) unsaved.delete(file.name)
  else unsaved.set(file.name, file)
  document.querySelectorAll("#fh-file-list li").forEach((li) => li.classList.toggle("unsaved", unsaved.has(li.dataset.name)))
  statusFile.classList.toggle("unsaved", unsaved.has(current.name))
  saveButton.disabled = !unsaved.has(current.name)
}

addEventListener("beforeunload", (e) => { if (unsaved.size) e.preventDefault() })

/** The file as it is on the server's disk, or null where it cannot be had. */
async function onDisk(name) {
  const res = await fetch(cfg.basePath + "edit/file/" + name)
  return res.ok ? stateOf(await res.text(), []).doc : null
}

/** What makes `to` of `from`, without what they begin and end with alike, so that the cursor stays. */
function change(from, to) {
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
  if (!file) return
  const disk = await onDisk(file.name)
  if (!disk || file !== current || unsaved.has(file.name) || disk.eq(file.saved)) return
  view.dispatch({ changes: change(view.state.doc, disk) })
  file.saved = view.state.doc
  mark(file)
}
addEventListener("focus", refresh)

let opening = null

async function openFile(f) {
  if (!view) return
  opening = f
  let file = unsaved.get(f.name)
  if (!file) {
    const res = await fetch(cfg.basePath + "edit/file/" + f.name)
    const text = res.ok ? await res.text() : null
    if (opening !== f) return
    if (text === null) { setMsg("could not load " + f.name); return }
    const left = stateOf(text, lspClient ? lspClient.plugin("file://" + encodeURI(f.path), "pkl") : [])
    file = { name: f.name, saved: left.doc, left }
  }
  if (current) current.left = view.state
  current = file
  statusFile.textContent = f.name
  document.querySelectorAll("#fh-file-list li").forEach((li) => li.classList.toggle("active", li.dataset.name === f.name))
  setMsg("")
  view.setState(file.left)
  // It may have been left before the colours were loaded.
  view.dispatch({ effects: coloursComp.reconfigure(colours) })
  mark(file)
  showBuild()
  view.focus()
}

function goTo(line) {
  if (line) view.dispatch({ selection: { anchor: line.from }, effects: EditorView.scrollIntoView(line.from, { y: "center" }) })
}

/** To `text` in the file `name`, or to where it was; false where it is none of the files. */
async function goToPlace(name, line, text) {
  const file = files.find((f) => f.name === name)
  if (!file) return false
  show("text")
  if (current?.name !== name) await openFile(file)
  // It did not load, or another was opened meanwhile.
  if (current?.name !== name) return true
  const doc = view.state.doc
  goTo(lineOf(doc, line, text) ?? doc.line(Math.min(line, doc.lines)))
  return true
}

// --- what is wrong with the site on disk, or with the text not yet there -----
let siteError = null
let draftError = null
let build = null
const placesIn = (name) => build?.places.filter((p) => p.file === name) ?? []
const showBuild = () => { if (view && current) view.dispatch(showPlaces(placesIn(current.name))) }

const statusBuild = document.getElementById("fh-status-build")
statusBuild.addEventListener("click", () => {
  const place = build.places[0]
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

listen(cfg.basePath + "edit/build", (error) => {
  siteError = error
  tellBuild()
})

async function save() {
  if (!current) return
  const file = current
  const doc = view.state.doc
  setMsg("saving…")
  const res = await fetch(cfg.basePath + "edit/file/" + file.name, { method: "PUT", body: doc.toString() })
  if (!res.ok) { setMsg("save failed"); return }
  file.saved = doc
  mark(file)
  draftText()
  tellBuild()
  // Saving a file no dashboard reads is allowed (you may be writing it before
  // the key that names it), but silence would read as "it is live" — which it
  // is not until site.pkl imports it.
  const saved = await res.json().catch(() => null)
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
addEventListener("keydown", (e) => {
  if ((e.metaKey || e.ctrlKey) && e.key === "s") { e.preventDefault(); save() }
})

// --- dump refresh ------------------------------------------------------------
// On-demand `POST system/dump/refresh`: re-fetch the entity dump from HA;
// the server swaps it in only if every dashboard still builds (validate-then-
// swap; the old dump is kept as a dated backup). Result lands in the status bar.
const dumpBtn = document.getElementById("fh-dump-refresh")
dumpBtn.addEventListener("click", async () => {
  dumpBtn.disabled = true
  setMsg("refreshing dump…")
  try {
    const res = await fetch(cfg.basePath + "system/dump/refresh", { method: "POST" })
    if (!res.ok) { setMsg("dump refresh -> " + res.status); return }
    const r = await res.json()
    if (r.status === "unchanged") setMsg("dump refresh: home unchanged")
    else if (r.status === "swapped") setMsg("dump refreshed ✓" + (r.backup ? " (old kept as " + r.backup + ")" : ""))
    else if (r.status === "rejected") setMsg("dump refresh rejected: " + r.errors.map((e) => e.slug + ": " + e.error).join(" | "))
    else if (r.status === "waiting") setMsg("dump refresh goes on; it waits for Home Assistant if that is starting. The log tells how it ended")
    else setMsg("dump refresh: unexpected response")
  } catch (e) {
    setMsg("dump refresh failed: " + e.message)
  } finally {
    dumpBtn.disabled = false
  }
})

// --- preview ---------------------------------------------------------------
// The site as it would be with what is unsaved: the server's for this page of
// the editor alone, under a name that goes with the stream it is told on.
const previewSel = document.getElementById("fh-preview-slug")
const previewFrame = document.getElementById("fh-preview-frame")
let draft = null
const draftUrl = () => cfg.basePath + "edit/draft/" + draft + "/"

function loadPreview() {
  if (draft && previewSel.value) previewFrame.src = draftUrl() + "d/" + previewSel.value
}
previewSel.addEventListener("change", () => { card.forget(); loadPreview() })

listen(cfg.basePath + "edit/draft", async (told) => {
  if (!told.id) {
    draftError = told.problem
    tellBuild()
    return
  }
  draft = told.id
  drafted = "{}"
  await draftText()
  loadPreview()
})

let drafted = "{}"
/** Shows what is unsaved. Not at each letter: half of an edit does not build. */
async function draftText() {
  if (!draft) return
  if (current) current.left = view.state
  const texts = JSON.stringify(Object.fromEntries([...unsaved].map(([name, file]) => [name, file.left.doc.toString()])))
  if (texts === drafted) return
  drafted = texts
  const res = await fetch(draftUrl().slice(0, -1), { method: "PUT", body: texts, headers: { "Content-Type": "application/json" } })
  if (!res.ok) drafted = null
}

const toPreview = (message) => previewFrame.contentWindow?.postMessage(message, location.origin)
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
  toLine: goToCard,
  async textOf(name) {
    if (current?.name === name) return view.state.doc.toString()
    const file = unsaved.get(name)
    if (file) return file.left.doc.toString()
    return (await onDisk(name))?.toString() ?? null
  },
  async edit(name, { from, to, insert, at }) {
    const file = files.find((f) => f.name === name)
    if (file && current?.name !== name) await openFile(file)
    if (current?.name !== name) return false
    view.dispatch({
      changes: { from, to, insert },
      selection: { anchor: at },
      effects: EditorView.scrollIntoView(at, { y: "center" }),
      userEvent: "move.card",
    })
    return true
  },
})

const pickButton = document.getElementById("fh-pick")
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

// A card picked or asked for in the preview (`overlay.js`).
addEventListener("message", (e) => {
  if (e.source !== previewFrame.contentWindow) return
  const { type, slug, nodeId } = e.data
  if (type === "fh-picked") card.pick(slug, nodeId)
  else if (type === "fh-source") goToCard(slug, nodeId)
})

async function goToCard(slug, nodeId) {
  const res = await fetch(draftUrl() + "edit/node/" + slug + "/" + encodeURIComponent(nodeId) + "/source")
  const place = res.ok ? await res.json() : null
  if (!place || !(await goToPlace(place.file, place.line, place.text))) setMsg("no line of these files makes this card")
}

// --- file list -------------------------------------------------------------
let files = []
async function loadFiles() {
  try {
    const r = await fetch(cfg.basePath + "edit/files")
    if (!r.ok) { setMsg("GET edit/files -> " + r.status); return }
    files = await r.json()
  } catch (e) { setMsg("could not load file list: " + e.message); return }

  // The pages being SERVED. They are keys in the entrypoint, not files, so the
  // preview list comes from the runtime rather than from the file list.
  let paths = []
  try {
    const r = await fetch(cfg.basePath + "edit/dashboards")
    if (r.ok) paths = await r.json()
  } catch (e) { setMsg("could not load dashboard list: " + e.message) }

  const list = document.getElementById("fh-file-list")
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
    li.addEventListener("click", () => { show("text"); openFile(f) })
    list.appendChild(li)
  }
  for (const path of paths) {
    const opt = document.createElement("option")
    opt.value = path
    opt.textContent = path
    previewSel.appendChild(opt)
  }
  previewSel.value = cfg.defaultPath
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
loadFiles()
