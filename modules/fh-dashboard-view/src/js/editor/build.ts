import { type Range, StateEffect, StateField, type Text, type TransactionSpec } from "@codemirror/state"
import { Decoration, type DecorationSet, EditorView, WidgetType } from "@codemirror/view"

/** `quote.text` is the line without its indentation, and `from` counts from there. */
export type Place = {
  file: string
  line: number
  message: string
  quote: { text: string; from: number; length: number } | null
}

/** Why the site on disk is not the one served (`BuildError`). */
export type BuildError = { message: string; places: Place[] }

const RETRY = 5_000

/** Tells `on` each thing the server says at `url`, until what is returned is called. */
export function listen<A>(url: string, on: (told: A) => void): () => void {
  let stopped = false
  let events: EventSource
  const open = () => {
    if (stopped) return
    events = new EventSource(url)
    events.onmessage = (e) => on(JSON.parse(e.data))
    // It reconnects by itself, but not after an answer that is no stream, such as
    // the ingress's while the add-on restarts.
    events.onerror = () => {
      if (events.readyState === EventSource.CLOSED) setTimeout(open, RETRY)
    }
  }
  open()
  return () => {
    stopped = true
    events.close()
  }
}

class Message extends WidgetType {
  constructor(readonly text: string) {
    super()
  }
  eq(other: Message) {
    return other.text === this.text
  }
  toDOM() {
    const box = document.createElement("div")
    box.className = "fh-build-message"
    box.textContent = this.text
    return box
  }
}

/** The line that was `line`, the nearest that reads `text` as it did: more may have been written above it since. */
export function lineOf(doc: Text, line: number, text?: string) {
  const reads = (n: number) =>
    n >= 1 && n <= doc.lines && (text === undefined || doc.line(n).text.trim() === text.trim())
  for (let away = 0; away < doc.lines; away++)
    for (const n of [line + away, line - away]) if (reads(n)) return doc.line(n)
  return null
}

const setPlaces = StateEffect.define<Place[]>()

const marked = (doc: Text, places: Place[]): DecorationSet => {
  const ranges: Range<Decoration>[] = []
  for (const place of places) {
    const line = lineOf(doc, place.line, place.quote?.text)
    if (!line) continue
    const indent = line.text.length - line.text.trimStart().length
    const from = line.from + indent + (place.quote?.from ?? 0)
    const to = Math.min(place.quote ? from + place.quote.length : line.to, line.to)
    if (from < to) ranges.push(Decoration.mark({ class: "fh-build-at" }).range(from, to))
    ranges.push(Decoration.widget({ widget: new Message(place.message), block: true, side: 1 }).range(line.to))
  }
  return Decoration.set(ranges, true)
}

// Not `setDiagnostics` of @codemirror/lint: the language server's replace all that is there.
export const buildMessages = StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update: (now, tr) =>
    tr.effects.reduce(
      (kept, e) => (e.is(setPlaces) ? marked(tr.state.doc, e.value) : kept),
      now.map(tr.changes),
    ),
  provide: (field) => EditorView.decorations.from(field),
})

export const showPlaces = (places: Place[]): TransactionSpec => ({ effects: setPlaces.of(places) })
