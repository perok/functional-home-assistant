import { type Arg, type Catalogue, el, type Field, fieldsOf, labelled, type Option } from "./fields"
import { part } from "./dom"

/** What makes a card (`CardCall`): `arg` where the form can show what is given. */
export type Call = { from: string; name: string; takes: { text: string; arg: Arg | null }[]; options: string[] }

const same = (a: Arg | null, b: Arg | null) => JSON.stringify(a) === JSON.stringify(b)

/** What a card that is there is given, each to be changed by itself. */
export function setForm(on: { pages: () => Option[]; set: (index: number, arg: Arg) => void }) {
  const form = part<HTMLFormElement>("fh-set")
  let all: Catalogue | string | null = null
  let call: Call | null = null
  // One without a field is only told.
  let drawn: { call: Call; fields: (Field | null)[] } | null = null

  const asDrawn = (now: Call) =>
    drawn !== null &&
    drawn.call.from === now.from &&
    drawn.call.name === now.name &&
    drawn.fields.length === now.takes.length &&
    drawn.call.options.join() === now.options.join() &&
    drawn.fields.every((field, i) => (field ? same(field.arg(), now.takes[i].arg) : drawn!.call.takes[i].text === now.takes[i].text))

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
    const card = listed(made, all)
    if (!card) return
    // Else the field one is in would be gone at each change.
    if (asDrawn(made)) return
    const fields = fieldsOf(card, all, on.pages()).map((field, i) => {
      const { arg } = made.takes[i]
      return arg && field?.set(arg) ? field : null
    })
    drawn = { call: made, fields }
    const rows = fields.flatMap((field, i) => {
      if (field && !field.element) return []
      const row = labelled(card.takes![i], field?.element ?? inText(made.takes[i].text))
      row.addEventListener("change", () => {
        const arg = field?.arg()
        if (arg && !same(arg, call?.takes[i]?.arg ?? null)) on.set(i, arg)
      })
      return [row]
    })
    const options = made.options.length ? [el("p", {}, "Set in the text:"), ...made.options.map(inText)] : []
    form.replaceChildren(el("b", {}, card.name), el("p", {}, card.doc), ...(rows.length ? rows : ["It takes nothing but the cards in it."]), ...options)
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
      drawn = null
      draw()
    },
  }
}
