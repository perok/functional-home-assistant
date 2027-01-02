import { combo, type Option } from "./combo"
import { el } from "./dom"
import { allIcons, iconOf } from "./icons"

/** What an argument is asked for as (`catalogue.pkl`). */
type Input = {
  kind: "entity" | "area" | "floor" | "text" | "page" | "icon" | "number" | "switch" | "choice" | "tap" | "cards"
  of?: string[]
  choices?: string[]
  /** Of the choices, as its module has it. */
  doc?: string | null
}
type Parameter = {
  name: string
  /** None where there is no way to ask for it. */
  input?: Input
}
export type Card = {
  from: string
  name: string
  /** What it is called here, where its function says (`InEditor`). */
  title?: string | null
  doc: string
  several: boolean
  /** None for one that is no function. */
  takes?: Parameter[]
  /** Which of the catalogue's `options` can be called on it; none for several cards. */
  options?: string
}
export const titleOf = (card: { title?: string | null; name: string }) => card.title ?? card.name
/** What can be called on a card, as `.icon(…)`. */
export type Extra = { name: string; doc: string; takes: Parameter[] }
/** What a tap can be: a function that gives one. */
type Tap = { from: string; name: string; title?: string | null; classes: string[]; takes: Parameter[] }
type Member = { key: string; name: string }

/** What can be added, and what of the home it can be given (`CardCatalogue`). */
export type Catalogue = {
  cards: Card[]
  taps: Tap[]
  options: Record<string, Extra[]>
  entities: (Member & { id: string; icon?: string | null; classes: string[] })[]
  areas: Member[]
  floors: Member[]
}

export type Arg = { kind: "entity" | "area" | "floor" | "text"; value: string } | { kind: "number"; value: number } | { kind: "switch"; value: boolean } | { kind: "cards" } | Called
/** What a function gives, in the order `CardCall` writes it. */
type Called = { kind: "call"; from: string; name: string; takes: Arg[] }
/** `null` for as long as nothing usable is given. */
export type Field = {
  element: HTMLElement | null
  arg: () => Arg | null
  /** Whether it can be shown here. */
  set: (to: Arg) => boolean
  /** Shows the text of something else that is given, until one is chosen for it. */
  other?: (text: string) => void
}

const Labels: Record<Input["kind"], string> = {
  entity: "Entity", area: "Area", floor: "Floor", text: "Text", page: "Page", icon: "Icon", number: "Number", switch: "On", choice: "Kind", tap: "When tapped", cards: "",
}

/** One of `all`: a list to choose from, or a field to find it in where they are many. */
function oneOf(all: Option[]) {
  if (all.length >= 9) return combo(all)
  const element = el("select", {}, ...all.map((o) => el("option", { value: o.value, textContent: o.text })))
  return {
    element,
    value: () => element.value || null,
    other: (text: string) => { element.prepend(el("option", { value: "", textContent: text, selected: true })) },
    set: (to: string) => all.some((o) => o.value === to) && ((element.value = to), true),
  }
}

/** What a tap does, and what that is given. One that is given a tap has one that is not (`within`). */
function tapField({ of }: Input, all: Catalogue, pages: Option[], within: boolean): Field {
  const taps = all.taps.filter((t) =>
    (!of || t.classes.some((c) => of.includes(c))) && !(within && t.takes.some((p) => p.input?.kind === "tap")))
  const what = el("select", {}, ...taps.map((t, i) => el("option", { value: String(i), textContent: titleOf(t) })))
  const given = el("span", { className: "tap" })
  let fields: Field[] = []
  const show = () => {
    const { takes } = taps[+what.value]
    fields = takes.map((t) => fieldOf(t.input!, all, pages, true))
    given.replaceChildren(...fields.flatMap(({ element }, i) =>
      !element ? [] : [takes.length > 1 ? el("span", { className: "take" }, called(takes[i]), element) : element]))
  }
  what.addEventListener("change", show)
  show()
  return {
    element: el("span", { className: "tap" }, what, given),
    arg() {
      const takes = fields.map((f) => f.arg()).filter((a) => a !== null)
      const { from, name } = taps[+what.value]
      return takes.length === fields.length ? { kind: "call", from, name, takes } : null
    },
    set(to) {
      if (to.kind !== "call") return false
      const at = taps.findIndex((t) => t.from === to.from && t.name === to.name && t.takes.length === to.takes.length)
      if (at < 0) return false
      what.value = String(at)
      show()
      return fields.every((f, i) => f.set(to.takes[i]))
    },
  }
}

function fieldOf(input: Input, all: Catalogue, pages: Option[], within = false): Field {
  const picked = (kind: "entity" | "area" | "floor" | "text", options: Option[], from = oneOf(options)): Field => {
    const { element, value, set } = from
    return {
      element,
      arg: () => { const v = value(); return v === null ? null : { kind, value: v } },
      set: (to) => to.kind === kind && set(to.value),
    }
  }
  const members = (of: Member[]) => of.map((m) => ({ value: m.key, text: m.name }))
  const entities = (of?: string[]) =>
    all.entities.filter((e) => !of || e.classes.some((c) => of.includes(c))).map((e) => ({ value: e.key, text: `${e.name} (${e.id})`, drawn: () => drawn(e) }))
  /** What kind it is before all: many have the same name. */
  const drawn = ({ name, id, icon }: Catalogue["entities"][number]) => {
    const [domain, ...rest] = id.split(".")
    return [icon ? iconOf(icon) : el("i"), name, el("span", { className: "id" }, " (", el("b", {}, domain), `.${rest.join(".")})`)]
  }
  switch (input.kind) {
    case "cards":
      return { element: null, arg: () => ({ kind: "cards" }), set: (to) => to.kind === "cards" }
    case "entity": {
      const from = oneOf(entities(input.of))
      return { ...picked("entity", [], from), other: from.other }
    }
    case "area":
      return picked("area", members(all.areas))
    case "floor":
      return picked("floor", members(all.floors))
    case "choice": {
      const field = picked("text", (input.choices ?? []).map((c) => ({ value: c, text: c })))
      return input.doc ? { ...field, element: el("span", { className: "choice" }, field.element!, el("small", {}, ...briefly(input.doc))) } : field
    }
    case "number": {
      const element = el("input", { type: "number", step: "any" })
      return { element, arg: () => (element.value === "" ? null : { kind: "number", value: element.valueAsNumber }), set: (to) => to.kind === "number" && ((element.valueAsNumber = to.value), true) }
    }
    case "switch": {
      // On at first: an option is added for what it does.
      const element = el("input", { type: "checkbox", role: "switch", checked: true })
      return { element, arg: () => ({ kind: "switch", value: element.checked }), set: (to) => to.kind === "switch" && ((element.checked = to.value), true) }
    }
    // Any text, since Home Assistant may have another set (`hue:`), which is not drawn here.
    case "icon":
      return picked("text", [], combo([], allIcons))
    case "text": {
      const element = el("input", { type: "text" })
      return { element, arg: () => (element.value === "" ? null : { kind: "text", value: element.value }), set: (to) => to.kind === "text" && ((element.value = to.value), true) }
    }
    case "page":
      return picked("text", pages)
    case "tap":
      return tapField(input, all, pages, within)
  }
}

/** One for each it takes, `null` where there is none. */
export const fieldsOf = (of: { takes?: Parameter[] }, all: Catalogue, pages: Option[]) => (of.takes ?? []).map((t) => (t.input ? fieldOf(t.input, all, pages) : null))

/** `element` beside what the argument is called, or what kind it is: many of the library's are one letter. */
export const labelled = (of: Parameter, element: HTMLElement) => el("label", {}, called(of), element)

const called = ({ name, input }: Parameter) => (name.length > 1 ? words(name) : input ? Labels[input.kind] : "Given")

/** `maxWidth` as it is read. */
const words = (name: string) => name[0].toUpperCase() + name.slice(1).replace(/[A-Z]/g, (c) => " " + c.toLowerCase())

/** What a doc comment says first. */
export const briefly = (doc: string) => docOf(doc.split("\n\n")[0])

/** A doc comment as it is read: the code and the names in it set apart. */
export const docOf = (text: string) =>
  text.split(/`([^`]+)`|\[\[([^\]]+)\]\]/).map((t, i) => (i % 3 && t ? el("span", { className: "in-code" }, t) : (t ?? "")))
