import { part } from "./dom"
import type { ToPreview } from "./messages"

/** Which item of a list a card is written as. */
export type Item = { file: string; line: number; column: number }

/** Changes of one text, and which item the card is then, if it still is (`CardEdits`). */
export type Edit = { changes: { from: number; to: number; insert: string }[]; item: Item | null }

/** `why` is said where a card can go neither way. */
export type Can = { up: Edit | null; down: Edit | null; remove: Edit | null; why: string | null }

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
  can: (text: string, item: Item) => Promise<Can | null>
  /** Whether it was made: not in another text than the one it is for. */
  edit: (file: string, text: string, edit: Edit) => Promise<boolean>
  toLine: (page: string, card: string) => void
}

/** The card picked in the preview, and what can be done to it. */
export function cardPanel(editor: Editor) {
  const panel = part("fh-card")
  const buttons = {
    up: part<HTMLButtonElement>("fh-card-up"),
    down: part<HTMLButtonElement>("fh-card-down"),
    remove: part<HTMLButtonElement>("fh-card-remove"),
  }
  type Way = keyof typeof buttons
  const ways = Object.keys(buttons) as Way[]
  let shown: string | null = null
  let page = ""
  let item: Item | null = null
  let can: { text: string; edits: Can } | null = null
  // What is asked last is what counts.
  let turn = 0

  const show = (card: string | null) => {
    shown = card
    editor.toPreview({ type: "fh-show", nodeId: card })
  }

  function say(why: string, edits?: Can) {
    panel.hidden = false
    for (const way of ways) buttons[way].disabled = !edits?.[way]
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
    if (!builds) return say(made + "The unsaved text does not compile, so nothing can be done to it.")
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
    const edits = await editor.can(text, at)
    if (mine !== turn) return
    if (!edits) return say("The server did not say what can be done to it.")
    can = { text, edits }
    say(made + (edits.why ?? ""), edits)
  }

  async function change(way: Way) {
    const edit = can?.edits[way]
    if (!can || !edit || !item) return
    const mine = ++turn
    const { text } = can
    can = null
    say("")
    if (!(await editor.edit(item.file, text, edit))) return say("The text is not what it was. Pick the card again.")
    if (!edit.item) {
      forget()
      show(null)
      await editor.drafted()
      return
    }
    await lookUp(edit.item)
    if (mine !== turn || !(await editor.drafted())) return
    const { file, line, column } = edit.item
    const res = await editor.fromDraft("edit/card?" + new URLSearchParams({ file, line: String(line), column: String(column) }))
    const now: { card: string } | null = res.ok ? await res.json() : null
    if (mine === turn) show(now?.card ?? null)
  }

  for (const way of ways) buttons[way].addEventListener("click", () => change(way))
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
