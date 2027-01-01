import { addForm, type NewCard } from "./add"
import type { catalogue } from "./catalogue"
import type { Arg } from "./fields"
import { type Call, setForm, type Which } from "./set"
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
  call: Call | null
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

export type Pane = "files" | "text" | "preview"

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
  /** `arg` as the one argument of the card at `item`. */
  set: (text: string, item: Item, which: Which, arg: Arg) => Promise<Put>
  /** `.name(…)` called on it too. */
  option: (text: string, item: Item, name: string, takes: Arg[]) => Promise<Put>
  catalogue: ReturnType<typeof catalogue>
  pages: () => { value: string; text: string }[]
  /** Whether it was made: not in another text than the one it is for. */
  edit: (file: string, text: string, edit: Edit) => Promise<boolean>
  /** The line a card is written on, in the text whether or not that is shown. */
  toLine: (at: { file: string; line: number; text?: string }) => void
  /** Where the page has room for one pane alone. */
  pane: (pane: Pane) => void
}

/** The card picked in the preview, and what can be done to it: over the text,
 *  which its form takes the place of. The bar under the preview (`fh-peek`) is
 *  for what is done there: saying where a card is to go, and on a narrow page,
 *  where the text is another pane, what was picked. */
export function cardPanel(editor: Editor) {
  const panel = part("fh-card")
  const peek = part("fh-peek")
  const main = part("fh-main")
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
  const setting = setForm({
    pages: editor.pages,
    set: (which, arg) => tell((text, at) => editor.set(text, at, which, arg)),
    option: (name, takes) => tell((text, at) => editor.option(text, at, name, takes)),
    remove: (option) => tell(async (_text, _at, { call }) => ({ edit: call?.options[option]?.remove })),
  })
  editor.catalogue.listen((found) => {
    adding.offer(found)
    setting.offer(found)
    if (!panel.hidden) again()
  })
  const views = { text: part<HTMLButtonElement>("fh-card-line"), form: part<HTMLButtonElement>("fh-card-form") }
  let asForm = false
  // What the form was told, one after the other: each is of the text the one before made.
  let told: Promise<void> = Promise.resolve()
  let telling = 0
  const puts = { after: part<HTMLButtonElement>("fh-card-after"), inside: part<HTMLButtonElement>("fh-card-inside") }
  const places = Object.keys(puts) as Where[]
  // The card that is on its way to where the next one picked is.
  let moving: { item: Item; text: string } | null = null
  let shown: string | null = null
  let place: Written | null = null
  let item: Item | null = null
  let can: { text: string; edits: Can } | null = null
  // What is asked last is what counts.
  let turn = 0

  // What was said last, but for that there is no form.
  let said = ""

  const editsNow = () => can?.edits

  const show = (card: string | null) => {
    shown = card
    editor.toPreview({ type: "fh-show", nodeId: card })
  }

  function name(text: string) {
    for (const id of ["fh-card-text", "fh-peek-text"]) part(id).textContent = text
  }

  /** Text or form, for whichever card is picked. */
  function lay() {
    main.dataset.view = asForm ? "form" : "text"
    views.text.setAttribute("aria-pressed", String(!asForm))
    views.form.setAttribute("aria-pressed", String(asForm))
    part("fh-form-none").hidden = !panel.hidden
    peek.hidden = panel.hidden
    part("fh-editor").classList.toggle("moving", moving !== null)
  }

  function view(form: boolean) {
    asForm = form
    adding.close()
    if (panel.hidden) lay()
    else again()
  }

  function say(why: string, edits?: Can) {
    panel.hidden = false
    lay()
    for (const way of ways) buttons[way].disabled = !edits?.[way]
    moveButton.disabled = !edits?.remove
    for (const where of places) puts[where].disabled = !edits?.[where]
    const room = { after: edits?.after ?? false, inside: edits?.inside ?? false }
    addButton.disabled = !room.after && !room.inside
    adding.allow(room)
    // While one is being made of what was set, there are no edits, and the form has the newer.
    const formed = edits ? setting.has(edits.call) : !why
    const showing = asForm && formed && !moving
    if (!showing) setting.hide()
    else if (edits && telling < 2) setting.show(edits.call)
    said = why
    part("fh-card-why").textContent = why || (asForm && !formed && !moving ? "It has no form: it is changed in the text." : "")
    part("fh-peek-why").textContent = why
  }

  const again = () => say(said, editsNow())

  function forget() {
    turn++
    shown = place = item = can = moving = null
    panel.hidden = true
    name("")
    lay()
    adding.close()
    setting.hide()
  }

  async function written(slug: string, id: string): Promise<Written | null> {
    const res = await editor.fromDraft("edit/node/" + slug + "/" + encodeURIComponent(id) + "/source")
    return res.ok ? res.json() : null
  }

  async function pick(slug: string, id: string) {
    const mine = ++turn
    place = item = can = null
    shown = id
    name("")
    say("Looking it up…")
    // What the form was left with is written first.
    await told
    // An id is by place, so one tapped before the preview has what is unsaved
    // can be another card's once it has.
    const tapped = await written(slug, id)
    const builds = await editor.drafted()
    const found = await written(slug, id)
    if (mine !== turn) return
    place = found
    if (tapped && tapped.text !== place?.text) {
      show(null)
      return say("The preview was behind the text. Tap the card again.")
    }
    name(place?.text ?? "")
    if (!place) return say("No line of these files makes it.")
    show(place.card)
    if (!asForm && !moving) editor.toLine(place)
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
    name(moving.text)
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
    name(card.name)
    await make(edit, text)
  }

  /** The form's change of the card, made of the text as it is once those before it are. */
  function tell(how: (text: string, at: Item, edits: Can) => Promise<Put>) {
    telling++
    told = told.then(async () => {
      if (!item || !can) return
      const mine = turn
      const at = item
      const { text, edits } = can
      can = null
      say("")
      const { edit, why } = await how(text, at, edits)
      if (mine === turn) {
        can = { text, edits }
        if (!edit) return say(why ?? "The server did not say how.", edits)
        if (!(await write(edit, text)) || !item || !can) return
        name(can.text.split("\n")[item.line - 1].trim())
        // Not waited for: the preview can take its time.
        void follow(edit)
      } else if (edit) await editor.edit(at.file, text, edit)
    }).finally(() => { telling-- })
  }

  async function make(edit: Edit, text: string) {
    if (await write(edit, text)) await follow(edit)
  }

  /** Whether it was, and there is a card to go on with. */
  async function write(edit: Edit, text: string) {
    if (!item) return false
    const mine = ++turn
    can = null
    say("")
    if (!(await editor.edit(item.file, text, edit))) {
      say("The text is not what it was. Pick the card again.")
      return false
    }
    if (!edit.item) {
      forget()
      show(null)
      await editor.drafted()
      return false
    }
    if (mine !== turn) return false
    await lookUp(edit.item)
    return mine === turn
  }

  /** Shows it in the preview, once that has it. */
  async function follow(edit: Edit) {
    if (!edit.item) return
    const mine = turn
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
    editor.pane("preview")
  })
  addButton.addEventListener("click", () => {
    adding.open()
  })
  part("fh-card-stay").addEventListener("click", () => {
    forget()
    show(null)
  })
  views.text.addEventListener("click", () => {
    view(false)
    const at = item ?? place
    if (at) editor.toLine(at)
  })
  views.form.addEventListener("click", () => view(true))
  part("fh-peek-edit").addEventListener("click", () => editor.pane("text"))
  part("fh-card-debug").addEventListener("click", () => {
    editor.pane("preview")
    editor.toPreview({ type: "fh-debug" })
  })
  for (const id of ["fh-card-around", "fh-peek-around"]) part(id).addEventListener("click", () => editor.toPreview({ type: "fh-around" }))

  return {
    pick,
    forget,
    asText: () => view(false),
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
