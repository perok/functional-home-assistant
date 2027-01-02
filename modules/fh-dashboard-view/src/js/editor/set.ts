import { type Arg, briefly, type Catalogue, docOf, type Extra, type Field, fieldsOf, labelled, titleOf } from "./fields"
import type { Edit } from "./card"
import type { Option } from "./combo"
import { el, part } from "./dom"

/** `arg` where the form can show what is given. */
type Given = { text: string; arg: Arg | null }

/** What makes a card (`CardCall`). An option's `name` is none where it is only to be shown. */
export type Call = {
  from: string
  name: string
  takes: Given[]
  options: { text: string; name: string | null; takes: Given[]; remove: Edit }[]
}

/** Which argument: of the card, or of the one of its options. */
export type Which = { option?: number; index: number }

/** `typing`: changed since it was last told, which the text is yet to hear of. `other`: the field was drawn with the text of what it cannot show. */
type Row = { which: Which; field: Field | null; other: boolean; typing: boolean }

const same = (a: Arg | null, b: Arg | null) => JSON.stringify(a) === JSON.stringify(b)

const given = (call: Call, { option, index }: Which): Given | undefined =>
  (option === undefined ? call.takes : call.options[option]?.takes)?.[index]

/** Without what is given: what its rows are of. */
const shape = ({ from, name, takes, options }: Call) => JSON.stringify([from, name, takes.length, options.map((o) => [o.name ?? o.text, o.takes.length])])

/** What a card that is there is given, each to be changed by itself. */
export function setForm(on: {
  pages: () => Option[]
  set: (which: Which, arg: Arg) => void
  /** `.name(…)` called on it too. */
  option: (name: string, takes: Arg[]) => void
  remove: (option: number) => void
}) {
  const form = part<HTMLFormElement>("fh-set")
  let all: Catalogue | string | null = null
  let call: Call | null = null
  // One without a field is only told.
  let drawn: { call: Call; rows: Row[] } | null = null

  const asDrawn = (now: Call) =>
    drawn !== null &&
    shape(drawn.call) === shape(now) &&
    drawn.rows.every(({ which, field, other, typing }) => {
      const { text, arg } = given(now, which)!
      const shown = field?.arg() ?? null
      return typing || (field && !(other && !shown) ? same(shown, arg) : given(drawn!.call, which)!.text === text)
    })

  /** For a change of which fields there are: what was typed until they are drawn anew would be lost. */
  function reshaped(tell: () => void) {
    drawn = null
    for (const e of form.elements) (e as HTMLInputElement).disabled = true
    tell()
  }

  const told = (why: string) => {
    drawn = null
    form.replaceChildren(why)
  }

  /** What is shown, and changed in the text alone. */
  const inText = (text: string) => el("code", { title: "Changed in the text" }, text)

  const listed = (made: Call, { cards }: Catalogue) =>
    cards.find((c) => c.from === made.from && c.name === made.name && c.takes?.length === made.takes.length)

  function draw() {
    const made = call
    if (form.hidden || !made) return
    if (typeof all === "string") return told(all)
    if (!all) return told("Looking up what it takes…")
    const found = all
    const card = listed(made, found)
    if (!card) return
    // Else the field one is in would be gone at each change.
    if (asDrawn(made)) return
    const pages = on.pages()
    const rows: Row[] = []
    /** The field for one argument, or its text. */
    const shown = (which: Which, field: Field | null) => {
      const { text, arg } = given(made, which)!
      const other = !(arg && field?.set(arg))
      if (other) field?.other?.(text)
      const fits = !other || field?.other ? field : null
      const row = { which, field: fits, other, typing: false }
      rows.push(row)
      if (fits && !fits.element) return null
      const element = fits?.element ?? inText(text)
      element.addEventListener("input", () => { row.typing = true })
      // Typed back to what it was is no change.
      element.addEventListener("focusout", () => { row.typing = false })
      element.addEventListener("change", () => {
        row.typing = false
        const now = fits?.arg()
        if (now && !same(now, (call && given(call, which)?.arg) ?? null)) on.set(which, now)
      })
      return element
    }
    const own = fieldsOf(card, found, pages).flatMap((field, index) => {
      const element = shown({ index }, field)
      return element ? [labelled(card.takes![index], element)] : []
    })
    const known = found.options[card.options ?? ""] ?? []
    const options = made.options.flatMap(({ name, takes }, option) => {
      if (name === null) return []
      const one = known.find((o) => o.name === name && o.takes.length === takes.length)
      const fields = one ? fieldsOf(one, found, pages) : takes.map(() => null)
      const elements = fields.flatMap((field, index) => shown({ option, index }, field) ?? [])
      const remove = el("button", { type: "button", title: `Remove ${name}`, ariaLabel: `Remove ${name}` }, "✕")
      remove.addEventListener("click", () => reshaped(() => on.remove(option)))
      return [el("div", { className: "option", title: one?.doc ?? "" }, el("label", {}, name, ...elements), remove)]
    })
    const others = made.options.flatMap(({ name, text }) => (name === null ? [inText(text)] : []))
    drawn = { call: made, rows }
    form.replaceChildren(
      el("b", {}, titleOf(card)),
      el("p", {}, ...docOf(card.doc)),
      ...(own.length ? own : ["It takes nothing but the cards in it."]),
      ...(options.length ? [el("h4", {}, "Options")] : []),
      ...options,
      ...(others.length ? [el("p", {}, "Set in the text:"), ...others] : []),
      ...more(known.filter((o) => !made.options.some((m) => m.name === o.name)), found, pages),
    )
  }

  /** What else can be called on the card: chosen, given what it takes, and then added. */
  function more(rest: Extra[], found: Catalogue, pages: Option[]) {
    if (!rest.length) return []
    const one = el("div", { className: "more", hidden: true })
    const choose = (chosen: Extra) => {
      which.open = false
      one.hidden = false
      const fields = fieldsOf(chosen, found, pages).filter((f) => f !== null)
      const add = el("button", { type: "button", className: "does" }, "Add")
      const takes = () => fields.map((f) => f.arg()).filter((a) => a !== null)
      const check = () => { add.disabled = takes().length !== fields.length }
      one.replaceChildren(
        el("b", {}, chosen.name),
        el("p", {}, ...docOf(chosen.doc)),
        ...fields.flatMap(({ element }, i) => (element ? [labelled(chosen.takes[i], element)] : [])),
        add,
      )
      one.oninput = check
      add.addEventListener("click", () => {
        const given = takes()
        reshaped(() => on.option(chosen.name, given))
      })
      check()
    }
    const which = el("details", { className: "offers" }, el("summary", {}, "Add an option…"), ...rest.map((o) => {
      const button = el("button", { type: "button" }, o.name, " ", el("small", {}, ...briefly(o.doc)))
      button.dataset.name = o.name
      button.addEventListener("click", () => choose(o))
      return button
    }))
    return [which, one]
  }

  form.addEventListener("submit", (e) => e.preventDefault())

  return {
    /** Whether `made` has a form, as far as is known. */
    has: (made: Call | null) => made !== null && (all === null || typeof all === "string" || listed(made, all) !== undefined),
    show(now: Call | null) {
      form.hidden = false
      call = now
      draw()
    },
    hide() {
      form.hidden = true
      drawn = null
    },
    offer(found: Catalogue | string) {
      all = found
      // Not from under one who types: the focus would go, and the rest of what is typed.
      if (!drawn?.rows.some((r) => r.typing)) drawn = null
      draw()
    },
  }
}
