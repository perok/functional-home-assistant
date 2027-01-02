import { has, type Option } from "./combo"
import { el, part } from "./dom"
import { type Arg, type Card, type Catalogue, docOf, type Field, fieldsOf, labelled, titleOf } from "./fields"
import type { Where } from "./card"

/** A card as chosen (`NewCard`). */
export type NewCard = { from: string; name: string; several: boolean; takes: Arg[] }

/** The form a card is chosen in, and given what it shows. */
export function addForm(on: {
  refresh: () => void
  pages: () => Option[]
  put: (card: NewCard, where: Where) => void
}) {
  const form = part<HTMLFormElement>("fh-add")
  const list = part("fh-add-list")
  const one = part("fh-add-one")
  const find = part<HTMLInputElement>("fh-add-find")
  const cards = part("fh-add-cards")
  const puts = { after: part<HTMLButtonElement>("fh-add-after"), inside: part<HTMLButtonElement>("fh-add-inside") }
  const places = Object.keys(puts) as Where[]
  let all: Catalogue | null = null
  let can = { after: false, inside: false }
  let chosen: { card: Card; fields: Field[] } | null = null

  /** The card as given, once all of it is. */
  function given(): NewCard | null {
    if (!chosen) return null
    const { from, name, several } = chosen.card
    const takes = chosen.fields.map((f) => f.arg()).filter((a) => a !== null)
    return takes.length === chosen.fields.length ? { from, name, several, takes } : null
  }

  function check() {
    const ready = given() !== null
    for (const where of places) puts[where].disabled = !ready || !can[where]
  }

  /** Whether all it takes can be asked for here. */
  const askable = (card: Card) => card.takes?.every((t) => t.input) ?? false

  function browse() {
    chosen = null
    list.hidden = false
    one.hidden = true
    if (!all) return
    const found = all.cards.filter((c) => has(`${titleOf(c)} ${c.name} ${c.doc} ${c.from}`, find.value))
    const listed = (c: Card) => {
      const own = c.from.startsWith("@") ? "" : ` ${c.from}`
      const button = el("button", { type: "button", disabled: !askable(c) }, titleOf(c), " ", el("small", {}, ...(c.title ? docOf(`\`${c.name}\` `) : []), ...docOf(c.doc.split("\n\n")[0]), own))
      button.dataset.name = c.name
      button.addEventListener("click", () => choose(c))
      return el("li", {}, button)
    }
    const others = found.filter((c) => !askable(c))
    cards.replaceChildren(
      ...found.filter(askable).map(listed),
      ...(others.length ? [el("li", {}, "Only to be written in the text:")] : []),
      ...others.map(listed),
    )
  }

  function choose(card: Card) {
    if (!all) return
    const fields = fieldsOf(card, all, on.pages()).filter((f) => f !== null)
    chosen = { card, fields }
    part("fh-add-name").textContent = titleOf(card)
    part("fh-add-doc").replaceChildren(...docOf(card.doc))
    part("fh-add-takes").replaceChildren(
      ...fields.flatMap(({ element }, i) => (element ? [labelled(card.takes![i], element)] : [])),
    )
    list.hidden = true
    one.hidden = false
    check()
  }

  find.addEventListener("input", browse)
  form.addEventListener("input", check)
  form.addEventListener("submit", (e) => e.preventDefault())
  part("fh-add-back").addEventListener("click", browse)
  part("fh-add-close").addEventListener("click", () => { form.hidden = true })
  for (const where of places)
    puts[where].addEventListener("click", () => {
      const card = given()
      if (card) on.put(card, where)
    })

  return {
    open() {
      form.hidden = false
      find.value = ""
      browse()
      if (!all) cards.textContent = "Looking up what there is…"
      on.refresh()
    },
    /** What can be added, or why that is not known. */
    offer(found: Catalogue | string) {
      if (typeof found === "string") cards.textContent = found
      else {
        all = found
        // Not from under a card being given what it takes.
        if (!chosen) browse()
      }
    },
    get shown() { return !form.hidden },
    close: () => { form.hidden = true },
    /** Where the card picked now can have another put. */
    allow(now: { after: boolean; inside: boolean }) {
      can = now
      check()
    },
  }
}
