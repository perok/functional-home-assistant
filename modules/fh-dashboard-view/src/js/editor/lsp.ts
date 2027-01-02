import { type Extension, Prec } from "@codemirror/state"
import { EditorView, keymap, ViewPlugin } from "@codemirror/view"
import { LSPClient, LSPPlugin, languageServerExtensions } from "@codemirror/lsp-client"
import { focus } from "./texts"

/** What the page says of its language server. */
export type LspState = "starting" | "ready" | "lost" | "blocked" | "none"

// The client's own 3 s cover `initialize` too, and one that times out there
// never asks again. pkl-lsp is a JVM started for this page: a Pi needs longer.
const TIMEOUT = 60_000

const ABOUT_THE_CLI = ["Could not find Pkl CLI", "Project sync successful"]

const RETRY_MIN = 1_000
const RETRY_MAX = 30_000

/** Whether the server is there and the socket did not get to it as one: a page is not told why a socket
 *  failed, but a plain request to the same address is answered 426 (`EditorProvider`). */
const isBlocked = (url: string) =>
  fetch(url.replace(/^ws/, "http")).then((r) => r.status === 426, () => false)

export const fileUri = (path: string) => "file://" + encodeURI(path)

type Position = { line: number; character: number }
type Found = { uri: string; range: { start: Position } }

/** What the page does for it: show the file at an address of the server's, if it can, and tell the author. */
export type Shower = { display: (uri: string) => Promise<EditorView | null>; say: (message: string) => void }

/**
 * The language server at the address told last, from `open` to `close`: a socket
 * that closes otherwise (a restart, a laptop asleep) is opened again, onto a new
 * server, which is told what is open. That one can have another address.
 */
export function languageServer(on: (state: LspState) => void, { display, say }: Shower) {
  let url: string | null = null
  let wanted = false
  const client = new LSPClient({
    extensions: languageServerExtensions(),
    timeout: TIMEOUT,
    notificationHandlers: {
      // The image has no Pkl CLI and needs none: the server has what either
      // language server would have asked it for.
      "window/showMessage": (_, params) => ABOUT_THE_CLI.some((m) => params.message.startsWith(m)),
    },
  })
  client.workspace.displayFile = display
  /** Goes to where the word at the cursor is written. Not the client's own, which is silent where there is no such place. */
  async function toDefinition(view: EditorView) {
    const plugin = LSPPlugin.get(view)
    if (!plugin) return
    client.sync()
    const position = plugin.toPosition(view.state.selection.main.head)
    const found = await client.request<object, Found | Found[] | null>("textDocument/definition", { textDocument: { uri: plugin.uri }, position })
    const place = Array.isArray(found) ? found[0] : found
    if (!place) { say("nothing is known of where that is written"); return }
    await goTo(view, place.uri, place.range.start)
  }
  async function goTo(view: EditorView, uri: string, { line, character }: Position) {
    const target = uri === LSPPlugin.get(view)?.uri ? view : await display(uri)
    if (!target) return
    const { doc } = target.state
    const at = Math.min(doc.line(Math.min(line + 1, doc.lines)).from + character, doc.length)
    target.dispatch({ selection: { anchor: at }, effects: EditorView.scrollIntoView(at, { y: "center" }) })
    focus(target)
  }
  const asks = (view: EditorView) => { toDefinition(view).catch((e) => say("could not ask where that is written: " + e.message)); return true }
  /** As Pkl files are written. Not the client's own, which is silent where there is nothing to do and why. */
  async function format(view: EditorView) {
    const plugin = LSPPlugin.get(view)
    if (!plugin) return
    client.sync()
    const { doc } = view.state
    const found = await client.request<object, { range: { start: Position; end: Position }; newText: string }[] | null>(
      "textDocument/formatting", { textDocument: { uri: plugin.uri }, options: { tabSize: 2, insertSpaces: true } })
    if (!found) { say("not formatted: there is a mistake in the text"); return }
    if (!found.length) { say("already formatted"); return }
    // Written in meanwhile, or another file is shown.
    if (view.state.doc !== doc) return
    view.dispatch({
      changes: found.map(({ range, newText }) => ({ from: plugin.fromPosition(range.start), to: plugin.fromPosition(range.end), insert: newText })),
      userEvent: "format",
    })
    say("formatted")
  }
  const formats = (view: EditorView) => { format(view).catch((e) => say("could not format: " + e.message)); return true }
  const ours = [
    Prec.high(keymap.of([
      { key: "F12", run: asks, preventDefault: true },
      { key: "Shift-Alt-f", run: formats, preventDefault: true },
    ])),
    EditorView.domEventHandlers({
      click(e, view) {
        const at = e.ctrlKey || e.metaKey ? view.posAtCoords({ x: e.clientX, y: e.clientY }) : null
        if (at === null) return false
        view.dispatch({ selection: { anchor: at } })
        return asks(view)
      },
    }),
    // A hint's links, of where its names are written: `file:///…/nav.pkl#L12,C3`. Hints are outside the
    // text, whose handlers do not hear them.
    ViewPlugin.define((view) => {
      const onClick = (e: MouseEvent) => {
        const link = (e.target as Element).closest<HTMLAnchorElement>(".cm-tooltip a[href]")
        if (!link) return
        const [uri, place = ""] = link.getAttribute("href")!.split("#")
        // Not in place of the editor, and what is unsaved in it.
        if (/^https?:/.test(uri)) { link.target = "_blank"; return }
        e.preventDefault()
        const [, line = 1, column = 1] = place.match(/^L(\d+)(?:,?C(\d+))?/) ?? []
        goTo(view, uri, { line: +line - 1, character: +column - 1 }).catch((e) => say("could not go there: " + e.message))
      }
      view.dom.addEventListener("click", onClick)
      return { destroy: () => view.dom.removeEventListener("click", onClick) }
    }),
  ]
  let retry = RETRY_MIN
  let again: ReturnType<typeof setTimeout> | undefined
  let now: WebSocket | null = null
  function open() {
    const socket = (now = new WebSocket(url!))
    const handlers = new Set<(message: string) => void>()
    let opened = false
    socket.onmessage = (e) => handlers.forEach((h) => h(e.data))
    socket.onopen = () => {
      if (socket !== now) return
      opened = true
      on("starting")
      client.connect({
        send: (message) => socket.send(message),
        subscribe: (h) => void handlers.add(h),
        unsubscribe: (h) => void handlers.delete(h),
      })
      client.initializing.then(
        () => {
          retry = RETRY_MIN
          on("ready")
        },
        () => socket.close(),
      )
    }
    socket.onclose = async () => {
      if (socket !== now) return
      client.disconnect()
      again = setTimeout(open, retry)
      retry = Math.min(retry * 2, RETRY_MAX)
      const state = !opened && (await isBlocked(socket.url)) ? "blocked" : "lost"
      if (socket === now) on(state)
    }
  }
  function close() {
    clearTimeout(again)
    const socket = now
    now = null
    client.disconnect()
    socket?.close()
  }
  function start() {
    on("starting")
    open()
  }
  return {
    /** Its part in the editor of a file, none where there is no server. */
    plugin: (uri: string): Extension => (url ? [client.plugin(uri, "pkl"), ours] : []),
    toDefinition: asks,
    format: formats,
    get formats() { return !!client.serverCapabilities?.documentFormattingProvider },
    /** Null where the server has none to tell of. */
    at(address: string | null) {
      const first = !url
      url = address ?? url
      if (!url) on("none")
      else if (first && wanted) start()
    },
    open() {
      wanted = true
      if (url) start()
    },
    close() {
      wanted = false
      close()
    },
  }
}
