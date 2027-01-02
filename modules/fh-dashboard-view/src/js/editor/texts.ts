import { Compartment, EditorState, type Extension, type Text } from "@codemirror/state"
import { EditorView, keymap, lineNumbers, highlightActiveLine } from "@codemirror/view"
import { defaultKeymap, history, historyKeymap, indentWithTab, undo, undoDepth } from "@codemirror/commands"
import { bracketMatching } from "@codemirror/language"
import { closeBrackets } from "@codemirror/autocomplete"
import { highlightSelectionMatches, search, searchKeymap } from "@codemirror/search"
import { buildMessages, lineOf, type Place, showPlaces } from "./build"
import { pklHighlighting } from "./highlight"

/** `saved` is the text the server has; `left`, the editor as it was when another file was opened over unsaved text. */
type Opened = { name: string; readOnly: boolean; saved: Text; left: EditorState }

/** A file, and what the language server calls it. */
export type Openable = { name: string; uri: string; readOnly?: boolean }

/** `now`: what another program wrote there since, and nothing was saved. */
export type Saved = { now: string } | { changed: boolean; used: boolean }

type Change = { from: number; to?: number; insert?: string }

type Page = {
  host: HTMLElement
  /** The file as it is on the server's disk, or null where it cannot be had. */
  load: (name: string) => Promise<string | null>
  /** The language server's part in the file at `uri`. */
  help: (uri: string) => Extension
  say: (message: string) => void
  /** What is unsaved may be another, or the file shown is. */
  marked: () => void
  /** Another file is shown. */
  opened: () => void
  /** The file shown was changed, and not by `edit`. */
  typed: (name: string) => void
  /** The writer went elsewhere. */
  left: () => void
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

/** Not where that would bring up a keyboard: there the author taps the text to write in it. */
export const focus = (view: EditorView) => { if (!matchMedia("(pointer: coarse)").matches) view.focus() }

/** Nothing changes the text, a command of the language server's neither. It has a cursor, to ask about what is
 *  there, which would bring up a phone's keyboard. */
const READ_ONLY = [
  EditorState.readOnly.of(true),
  EditorState.changeFilter.of(() => false),
  EditorView.contentAttributes.of({ inputmode: "none", "aria-readonly": "true" }),
]

/** The files' texts: the one shown, and those with unsaved text. */
export function texts(page: Page) {
  const extensions = [
    lineNumbers(), history(), highlightActiveLine(),
    bracketMatching(), closeBrackets(), search(), highlightSelectionMatches(),
    keymap.of([indentWithTab, ...defaultKeymap, ...searchKeymap, ...historyKeymap]),
    EditorView.updateListener.of((u) => {
      if (!u.docChanged || !current) return
      mark(current)
      if (!u.transactions.some((tr) => tr.isUserEvent("input.card"))) page.typed(current.name)
    }),
    EditorView.domEventHandlers({ blur: () => page.left() }),
    buildMessages,
    EditorView.theme({ "&": { fontSize: "13px" } }, { dark: true }),
  ]
  const coloursComp = new Compartment()
  let colours: Extension = []
  const stateOf = (doc: string, help: Extension) =>
    EditorState.create({ doc, extensions: [extensions, coloursComp.of(colours), help] })

  let current: Opened | null = null
  let opening: string | null = null
  const unsaved = new Map<string, Opened>()
  /** Where the cursor was in each file left. */
  const places = new Map<string, number>()

  // Guarded: a broken editor must never blank the file tree / preview.
  let view: EditorView | null = null
  try {
    view = new EditorView({ parent: page.host, state: stateOf("", EditorView.editable.of(false)) })
  } catch (err) {
    page.say("editor init failed: " + (err as Error).message)
    console.error(err)
  }
  pklHighlighting().then((loaded) => {
    colours = loaded
    view?.dispatch({ effects: coloursComp.reconfigure(colours) })
  })

  const now = (file: Opened) => (file === current && view ? view.state : file.left).doc

  function mark(file: Opened) {
    if (now(file).eq(file.saved)) unsaved.delete(file.name)
    else unsaved.set(file.name, file)
    page.marked()
  }

  /** As the editor would have it: its line ends, whatever the file's. */
  async function onDisk(name: string) {
    const text = await page.load(name)
    return text === null ? null : stateOf(text, []).doc
  }

  return {
    /** The name of the file shown. */
    get shown() { return current?.name ?? null },
    get readOnly() { return current?.readOnly ?? false },
    get view() { return view },
    get anyUnsaved() { return unsaved.size > 0 },
    isUnsaved: (name: string) => unsaved.has(name),
    unsaved: () => Object.fromEntries([...unsaved].map(([name, file]) => [name, now(file).toString()])),

    async of(name: string) {
      const file = current?.name === name ? current : unsaved.get(name)
      return (file ? now(file) : await onDisk(name))?.toString() ?? null
    },

    async open({ name, uri, readOnly = false }: Openable) {
      if (!view) return
      opening = name
      let file = unsaved.get(name)
      if (!file) {
        const text = await page.load(name)
        if (opening !== name) return
        if (text === null) { page.say("could not load " + name); return }
        const left = stateOf(text, [page.help(uri), readOnly ? READ_ONLY : []])
        file = { name, readOnly, saved: left.doc, left }
      }
      // CodeMirror throws where a message closes in another state than it opened in.
      const messages = view.dom.querySelectorAll<HTMLElement>(".cm-dialog-close")
      if (messages.length) {
        messages.forEach((close) => close.click())
        await new Promise((closed) => setTimeout(closed))
        if (opening !== name) return
      }
      if (current) {
        current.left = view.state
        places.set(current.name, view.state.selection.main.head)
      }
      current = file
      view.setState(file.left)
      // It may have been left before the colours were loaded.
      view.dispatch({ effects: coloursComp.reconfigure(colours) })
      const place = places.get(name)
      if (place !== undefined) {
        const at = Math.min(place, view.state.doc.length)
        view.dispatch({ selection: { anchor: at }, effects: EditorView.scrollIntoView(at, { y: "center" }) })
      }
      mark(file)
      page.opened()
      focus(view)
    },

    /** What is unsaved of a file that is gone, and is not the one shown. */
    forget(name: string) {
      unsaved.delete(name)
      places.delete(name)
      page.marked()
    },

    /** Takes what was saved elsewhere since, unless what is here is unsaved. */
    async refresh() {
      const file = current
      if (!file || !view || file.readOnly) return
      const disk = await onDisk(file.name)
      if (!disk || file !== current || unsaved.has(file.name) || disk.eq(file.saved)) return
      view.dispatch({ changes: difference(view.state.doc, disk) })
      file.saved = view.state.doc
      mark(file)
    },

    /** Hands the file shown to `send`: what the server answers, null where it took nothing. */
    async save(send: (file: { file: string; text: string; replaces: string }) => Promise<Saved | null>) {
      if (!current) return null
      const file = current
      const text = now(file).toString()
      const saved = await send({ file: file.name, text, replaces: file.saved.toString() })
      if (!saved) return null
      // The next save is over what is there now, unless that moves again.
      file.saved = stateOf("now" in saved ? saved.now : text, []).doc
      mark(file)
      return saved
    },

    /** To the line that was `line` and read `text`, or to where it was. */
    goTo(line: number, text?: string) {
      if (!view) return
      const doc = view.state.doc
      const at = (lineOf(doc, line, text) ?? doc.line(Math.min(line, doc.lines))).from
      view.dispatch({ selection: { anchor: at }, effects: EditorView.scrollIntoView(at, { y: "center" }) })
    },

    places: (wrong: Place[]) => view?.dispatch(showPlaces(wrong)),

    /** Changes the file shown, if that is `name` and still reads `text`. */
    edit(name: string, text: string, made: Change[], item: { line: number; column: number } | null) {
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

    get canUndo() { return view !== null && undoDepth(view.state) > 0 },
    undo: () => view !== null && undo(view),
    shownIn: (root: ShadowRoot) => view?.setRoot(root),
  }
}
