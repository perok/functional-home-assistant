import { part } from "./dom"
import { withPklTree } from "./highlight"
import type { ToPreview } from "./messages"
import { type Move, type Moves, movesOf } from "./moves"

/** Where a card of the preview is written (`CardPlaces.Place`): `card` is the one that is, itself or around it. */
export type Written = {
  card: string
  file: string
  line: number
  text: string
  item: { file: string; line: number; column: number } | null
}

type Editor = {
  toPreview: (message: ToPreview) => void
  drafted: () => Promise<boolean>
  fromDraft: (path: string) => Promise<Response>
  textOf: (file: string) => Promise<string | null>
  edit: (file: string, move: Move) => Promise<boolean>
  toLine: (page: string, card: string) => void
}

const offsetOf = (text: string, line: number, column: number) => {
  let from = 0
  for (let n = 1; n < line; n++) from = text.indexOf("\n", from) + 1
  return from + column - 1
}

const lineAndColumn = (text: string, at: number) => {
  const before = text.slice(0, at).split("\n")
  return { line: before.length, column: before[before.length - 1].length + 1 }
}

/** The card picked in the preview, and what can be done to it. */
export function cardPanel(editor: Editor) {
  const panel = part("fh-card")
  const [up, down] = [part<HTMLButtonElement>("fh-card-up"), part<HTMLButtonElement>("fh-card-down")]
  let shown: string | null = null
  let page = ""
  let item: { file: string; at: number; moves: Moves } | null = null
  // What is asked last is what counts.
  let turn = 0

  const show = (card: string | null) => {
    shown = card
    editor.toPreview({ type: "fh-show", nodeId: card })
  }

  function say(why: string, moves?: Moves) {
    panel.hidden = false
    up.disabled = !moves?.up
    down.disabled = !moves?.down
    part("fh-card-why").textContent = why
  }

  function forget() {
    turn++
    shown = item = null
    panel.hidden = true
  }

  async function pick(slug: string, id: string) {
    const mine = ++turn
    item = null
    page = slug
    shown = id
    part("fh-card-text").textContent = ""
    say("Looking it up…")
    const builds = await editor.drafted()
    const res = await editor.fromDraft("edit/node/" + slug + "/" + encodeURIComponent(id) + "/source")
    const place: Written | null = res.ok ? await res.json() : null
    if (mine !== turn) return
    part("fh-card-text").textContent = place?.text ?? ""
    if (!place) return say("No line of these files makes it.")
    show(place.card)
    const made = place.card === id ? "" : "What you tapped is made by this card. "
    if (!builds) return say(made + "The unsaved text does not compile, so nothing can be moved.")
    if (!place.item) return say(made + "It is not written in a list, so it has no order to change.")
    const { file, line, column } = place.item
    const text = await editor.textOf(file)
    if (text === null) return say("could not load " + file)
    const at = offsetOf(text, line, column)
    const moves = await withPklTree(text, (root) => movesOf(root, text, at))
    if (mine !== turn) return
    item = { file, at, moves }
    say(made + (moves.why ?? ""), moves)
  }

  async function move(way: "up" | "down") {
    const move = item?.moves[way]
    if (!item || !move) return
    const mine = ++turn
    const { file } = item
    const { at } = move
    say("")
    if (!(await editor.edit(file, move))) return say("could not load " + file)
    const text = (await editor.textOf(file))!
    const moves = await withPklTree(text, (root) => movesOf(root, text, at))
    if (mine !== turn) return
    item = { file, at, moves }
    say(moves.why ?? "", moves)
    if (!(await editor.drafted())) return
    const { line, column } = lineAndColumn(text, at)
    const res = await editor.fromDraft("edit/card?" + new URLSearchParams({ file, line: String(line), column: String(column) }))
    const now: { card: string } | null = res.ok ? await res.json() : null
    if (mine === turn) show(now?.card ?? null)
  }

  up.addEventListener("click", () => move("up"))
  down.addEventListener("click", () => move("down"))
  part("fh-card-line").addEventListener("click", () => {
    if (shown) editor.toLine(page, shown)
  })
  part("fh-card-debug").addEventListener("click", () => editor.toPreview({ type: "fh-debug" }))
  part("fh-card-around").addEventListener("click", () => editor.toPreview({ type: "fh-around" }))

  return {
    pick,
    forget,
    /** To a preview that was loaded again. */
    reshow: () => {
      if (shown) show(shown)
    },
    /** `file` was edited otherwise, so where the card stands in it is not known. */
    changed: (file: string) => {
      if (item?.file !== file) return
      forget()
      show(null)
    },
  }
}
