import { part } from "./dom"
import type { Where } from "./card"

/** What an argument is asked for as (`catalogue.pkl`). */
type Input = {
  kind: "entity" | "area" | "floor" | "text" | "icon" | "number" | "choice" | "tap" | "cards"
  of?: string[]
  choices?: string[]
}
type Card = { from: string; name: string; doc: string; several: boolean; takes: { name: string; input: Input }[] }
type Member = { key: string; name: string }

/** What can be added, and what of the home it can be given (`CardCatalogue`). */
export type Catalogue = {
  cards: Card[]
  entities: (Member & { id: string; classes: string[] })[]
  areas: Member[]
  floors: Member[]
}

type Arg = { kind: "entity" | "area" | "floor" | "text" | "toggle" | "open"; value: string } | { kind: "number"; value: number } | { kind: "cards" }
/** A card as chosen (`NewCard`). */
export type NewCard = { from: string; name: string; several: boolean; takes: Arg[] }

/** `null` for as long as nothing usable is given. */
type Field = { element: HTMLElement | null; arg: () => Arg | null }
type Option = { value: string; text: string }

const Labels: Record<Input["kind"], string> = {
  entity: "Entity", area: "Area", floor: "Floor", text: "Text", icon: "Icon", number: "Number", choice: "Kind", tap: "A tap", cards: "",
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, props: Record<string, string | boolean> = {}, ...children: (Node | string)[]) {
  const made: HTMLElementTagNameMap[K] = document.createElement(tag)
  Object.assign(made, props)
  made.append(...children)
  return made
}

const has = (text: string, find: string) => find.toLowerCase().split(/\s+/).every((word) => text.toLowerCase().includes(word))

/** One of `all`, with a text to find it by where they are many. */
function oneOf(all: Option[]) {
  const select = el("select")
  const draw = (find: string) =>
    select.replaceChildren(...all.filter((o) => has(o.text, find)).map((o) => el("option", { value: o.value, textContent: o.text })))
  draw("")
  const value = () => select.value || null
  if (all.length < 9) return { element: select, value }
  const find = el("input", { type: "search", placeholder: "Find…" })
  find.addEventListener("input", () => draw(find.value))
  return { element: el("span", {}, find, " ", select), value }
}

function fieldOf(input: Input, all: Catalogue, pages: Option[]): Field {
  const picked = (kind: "entity" | "area" | "floor" | "text" | "toggle" | "open", options: Option[]): Field => {
    const { element, value } = oneOf(options)
    return { element, arg: () => { const v = value(); return v === null ? null : { kind, value: v } } }
  }
  const members = (of: Member[]) => of.map((m) => ({ value: m.key, text: m.name }))
  const entities = (of?: string[]) =>
    all.entities.filter((e) => !of || e.classes.some((c) => of.includes(c))).map((e) => ({ value: e.key, text: `${e.name} (${e.id})` }))
  switch (input.kind) {
    case "cards":
      return { element: null, arg: () => ({ kind: "cards" }) }
    case "entity":
      return picked("entity", entities(input.of))
    case "area":
      return picked("area", members(all.areas))
    case "floor":
      return picked("floor", members(all.floors))
    case "choice":
      return picked("text", (input.choices ?? []).map((c) => ({ value: c, text: c })))
    case "number": {
      const element = el("input", { type: "number", step: "any" })
      return { element, arg: () => (element.value === "" ? null : { kind: "number", value: element.valueAsNumber }) }
    }
    case "text":
    case "icon": {
      const element = el("input", { type: "text", placeholder: input.kind === "icon" ? "mdi:fan" : "" })
      return { element, arg: () => (element.value === "" ? null : { kind: "text", value: element.value }) }
    }
    case "tap": {
      const does = { toggle: picked("toggle", entities()), open: picked("open", pages) }
      const what = el("select", {}, el("option", { value: "toggle", textContent: "toggles" }), el("option", { value: "open", textContent: "opens the page" }))
      const now = () => does[what.value as keyof typeof does]
      const show = () => { for (const one of Object.values(does)) one.element!.hidden = one !== now() }
      what.addEventListener("change", show)
      show()
      return { element: el("span", {}, what, " ", does.toggle.element!, does.open.element!), arg: () => now().arg() }
    }
  }
}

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

  function browse() {
    chosen = null
    list.hidden = false
    one.hidden = true
    if (!all) return
    cards.replaceChildren(
      ...all.cards
        .filter((c) => has(`${c.name} ${c.doc} ${c.from}`, find.value))
        .map((c) => {
          const own = c.from.startsWith("@") ? "" : ` ${c.from}`
          const button = el("button", { type: "button" }, c.name, " ", el("small", {}, c.doc.split("\n")[0] + own))
          button.addEventListener("click", () => choose(c))
          return el("li", {}, button)
        }),
    )
  }

  function choose(card: Card) {
    if (!all) return
    const from = all
    const fields = card.takes.map((t) => fieldOf(t.input, from, on.pages()))
    chosen = { card, fields }
    part("fh-add-name").textContent = card.name
    part("fh-add-doc").textContent = card.doc
    part("fh-add-takes").replaceChildren(
      ...fields.flatMap(({ element }, i) => {
        const { name, input } = card.takes[i]
        // The library's are often one letter, which tells nobody anything.
        return element ? [el("label", {}, Labels[input.kind] + (name.length > 1 ? ` (${name})` : ""), element)] : []
      }),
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
    close: () => { form.hidden = true },
    /** Where the card picked now can have another put. */
    allow(now: { after: boolean; inside: boolean }) {
      can = now
      check()
    },
  }
}
