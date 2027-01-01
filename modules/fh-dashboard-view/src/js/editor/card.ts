import { part } from "./dom"
import type { ToPreview } from "./messages"

/** Which item of a list a card is written as. */
export type Item = { file: string; line: number; column: number }

/** What to put in place of `from` to `to`, and which item the card is then. */
export type Edit = { from: number; to: number; insert: string; item: Item }

/** `why` is said where a card can go neither way (`CardMoves`). */
export type Moves = { up: Edit | null; down: Edit | null; why: string | null }

/** Where a card of the preview is written (`CardPlaces.Place`): `card` is the one that is, itself or around it. */
export type Written = {
  card: string
  file: string
  line: number
  text: string
  item: Item | null
}

type Editor = {
  toPreview: (message: ToPreview) => void
  drafted: () => Promise<boolean>
  fromDraft: (path: string) => Promise<Response>
  textOf: (file: string) => Promise<string | null>
  movesOf: (text: string, item: Item) => Promise<Moves | null>
  /** Whether it was made: not in another text than the one it is for. */
  edit: (text: string, edit: Edit) => Promise<boolean>
  toLine: (page: string, card: string) => void
}

/** The card picked in the preview, and what can be done to it. */
export function cardPanel(editor: Editor) {
  const panel = part("fh-card")
  const [up, down] = [part<HTMLButtonElement>("fh-card-up"), part<HTMLButtonElement>("fh-card-down")]
  let shown: string | null = null
  let page = ""
  let item: Item | null = null
  let can: { text: string; moves: Moves } | null = null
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
    shown = item = can = null
    panel.hidden = true
  }

  async function pick(slug: string, id: string) {
    const mine = ++turn
    item = can = null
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
    await lookUp(place.item, made)
  }

  /** What can be done to the card at `at`, in the text as it is now. */
  async function lookUp(at: Item, made = "") {
    const mine = turn
    // Before asking, so that an edit meanwhile is noticed (`changed`).
    item = at
    const text = await editor.textOf(at.file)
    if (mine !== turn) return
    if (text === null) return say("could not load " + at.file)
    const moves = await editor.movesOf(text, at)
    if (mine !== turn) return
    if (!moves) return say("The server did not say where it can go.")
    can = { text, moves }
    say(made + (moves.why ?? ""), moves)
  }

  async function move(way: "up" | "down") {
    const edit = can?.moves[way]
    if (!can || !edit) return
    const mine = ++turn
    const { text } = can
    can = null
    say("")
    if (!(await editor.edit(text, edit))) return say("The text is not what it was. Pick the card again.")
    await lookUp(edit.item)
    if (mine !== turn || !(await editor.drafted())) return
    const { file, line, column } = edit.item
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
