import { addForm, type NewCard } from "./add"
import type { catalogue } from "./catalogue"
import { part } from "./dom"
import type { ToPreview } from "./messages"

/** Which item of a list a card is written as. */
export type Item = { file: string; line: number; column: number }

/** Changes of one text, and which item the card is then, if it still is (`CardEdits`). */
export type Edit = { changes: { from: number; to: number; insert: string }[]; item: Item | null }

/** `why` is said where a card can go neither way. */
export type Can = {
  up: Edit | null
  down: Edit | null
  remove: Edit | null
  /** Whether another can be put there. */
  after: boolean
  inside: boolean
  why: string | null
}

export type Where = "after" | "inside"
/** The edit, or why there is none. */
export type Put = { edit?: Edit; why?: string }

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
  /** `item` put by the one at `to`. */
  move: (text: string, item: Item, to: Item, where: Where) => Promise<Put>
  /** `card` written by the one at `to`. */
  add: (text: string, to: Item, where: Where, card: NewCard) => Promise<Put>
  catalogue: ReturnType<typeof catalogue>
  pages: () => { value: string; text: string }[]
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
  const moveButton = part<HTMLButtonElement>("fh-card-move")
  const addButton = part<HTMLButtonElement>("fh-card-add")
  const adding = addForm({ refresh: editor.catalogue.refresh, pages: editor.pages, put: add })
  editor.catalogue.listen(adding.offer)
  const puts = { after: part<HTMLButtonElement>("fh-card-after"), inside: part<HTMLButtonElement>("fh-card-inside") }
  const places = Object.keys(puts) as Where[]
  // The card that is on its way to where the next one picked is.
  let moving: { item: Item; text: string } | null = null
  let shown: string | null = null
  let page = ""
  let item: Item | null = null
  let can: { text: string; edits: Can } | null = null
  // What is asked last is what counts.
  let turn = 0

  const editsNow = () => can?.edits

  const show = (card: string | null) => {
    shown = card
    editor.toPreview({ type: "fh-show", nodeId: card })
  }

  function say(why: string, edits?: Can) {
    panel.hidden = false
    panel.classList.toggle("moving", moving !== null)
    for (const way of ways) buttons[way].disabled = !edits?.[way]
    moveButton.disabled = !edits?.remove
    for (const where of places) puts[where].disabled = !edits?.[where]
    const room = { after: edits?.after ?? false, inside: edits?.inside ?? false }
    addButton.disabled = !room.after && !room.inside
    adding.allow(room)
    part("fh-card-why").textContent = why
  }

  function forget() {
    turn++
    shown = item = can = moving = null
    panel.hidden = true
    adding.close()
  }

  async function written(slug: string, id: string): Promise<Written | null> {
    const res = await editor.fromDraft("edit/node/" + slug + "/" + encodeURIComponent(id) + "/source")
    return res.ok ? res.json() : null
  }

  async function pick(slug: string, id: string) {
    const mine = ++turn
    item = can = null
    page = slug
    shown = id
    part("fh-card-text").textContent = ""
    say("Looking it up…")
    // An id is by place, so one tapped before the preview has what is unsaved
    // can be another card's once it has.
    const tapped = await written(slug, id)
    const builds = await editor.drafted()
    const place = await written(slug, id)
    if (mine !== turn) return
    if (tapped && tapped.text !== place?.text) {
      show(null)
      return say("The preview was behind the text. Tap the card again.")
    }
    part("fh-card-text").textContent = place?.text ?? ""
    if (!place) return say("No line of these files makes it.")
    show(place.card)
    const made = place.card === id ? "" : "What you tapped is made by this card. "
    if (!builds) return say(made + "The unsaved text does not compile, so nothing can be done to it.")
    if (!place.item) return say(made + "It is not written in a list, so it has no place to change.")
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
    if (moving && moving.item.file !== at.file) return say(moving.text + " is written in " + moving.item.file + ", and can only be moved within that.")
    can = { text, edits }
    // That it is alone in its list is nothing to a card that is to join it.
    const why = moving && edits.after ? "Put " + moving.text + " here?" : edits.why
    say(made + (why ?? ""), edits)
  }

  async function put(where: Where) {
    if (!moving || !can || !item) return
    const mine = turn
    const { text } = can
    const { edit, why } = await editor.move(text, moving.item, item, where)
    if (mine !== turn) return
    if (!edit) return say(why ?? "The server did not say how.", can.edits)
    part("fh-card-text").textContent = moving.text
    moving = null
    await make(edit, text)
  }

  async function add(card: NewCard, where: Where) {
    if (!can || !item) return
    const mine = turn
    const { text, edits } = can
    const { edit, why } = await editor.add(text, item, where, card)
    if (mine !== turn) return
    if (!edit) return say(why ?? "The server did not say how.", edits)
    adding.close()
    part("fh-card-text").textContent = card.name
    await make(edit, text)
  }

  async function make(edit: Edit, text: string) {
    if (!item) return
    const mine = ++turn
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
    if (mine !== turn) return
    const builds = await editor.drafted()
    if (mine !== turn) return
    if (!builds) return say("With this the text does not compile: the line below says why. Undo takes it back.", editsNow())
    const { file, line, column } = edit.item
    const res = await editor.fromDraft("edit/card?" + new URLSearchParams({ file, line: String(line), column: String(column) }))
    const now: { card: string } | null = res.ok ? await res.json() : null
    if (mine === turn) show(now?.card ?? null)
  }

  for (const way of ways)
    buttons[way].addEventListener("click", () => {
      const edit = can?.edits[way]
      if (can && edit) make(edit, can.text)
    })
  for (const where of places) puts[where].addEventListener("click", () => put(where))
  moveButton.addEventListener("click", () => {
    if (!item || !can) return
    moving = { item, text: part("fh-card-text").textContent ?? "" }
    can = null
    adding.close()
    say("Tap the card it is to stand after, or in.")
  })
  addButton.addEventListener("click", adding.open)
  part("fh-card-stay").addEventListener("click", () => {
    forget()
    show(null)
  })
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
      if (item?.file !== file && moving?.item.file !== file) return
      forget()
      show(null)
    },
  }
}
