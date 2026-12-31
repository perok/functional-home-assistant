import { type Arg, type Catalogue, el, type Field, fieldsOf, labelled, type Option } from "./fields"
import { part } from "./dom"

/** What makes a card (`CardCall`): `arg` where the form can show what is given. */
export type Call = { from: string; name: string; takes: { text: string; arg: Arg | null }[] }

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
    drawn.fields.every((field, i) => (field ? same(field.arg(), now.takes[i].arg) : drawn!.call.takes[i].text === now.takes[i].text))

  const told = (why: string) => {
    drawn = null
    form.replaceChildren(why)
  }

  function draw() {
    if (form.hidden) return
    const made = call
    if (!made) return told("What makes this card has no form. Its text has it all.")
    if (typeof all === "string") return told(all)
    if (!all) return told("Looking up what it takes…")
    const card = all.cards.find((c) => c.from === made.from && c.name === made.name)
    if (!card || card.takes.length !== made.takes.length) return told(`${made.name} takes what has no form. Its text has it all.`)
    // Else the field one is in would be gone at each change.
    if (asDrawn(made)) return
    const fields = fieldsOf(card, all, on.pages()).map((field, i) => {
      const { arg } = made.takes[i]
      return arg && field.set(arg) ? field : null
    })
    drawn = { call: made, fields }
    const rows = fields.flatMap((field, i) => {
      if (field && !field.element) return []
      const row = labelled(card.takes[i], field?.element ?? el("code", { title: "Written in a way that has no form" }, made.takes[i].text))
      row.addEventListener("change", () => {
        const arg = field?.arg()
        if (arg && !same(arg, call?.takes[i]?.arg ?? null)) on.set(i, arg)
      })
      return [row]
    })
    form.replaceChildren(el("b", {}, card.name), el("p", {}, card.doc), ...(rows.length ? rows : ["It takes nothing but the cards in it."]))
  }

  form.addEventListener("submit", (e) => e.preventDefault())

  return {
    /** `null` where it has no name to ask about. */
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
