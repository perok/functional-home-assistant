import { combo, type Option } from "./combo"
import { el } from "./dom"
import { allIcons } from "./icons"

/** What an argument is asked for as (`catalogue.pkl`). */
type Input = {
  kind: "entity" | "area" | "floor" | "text" | "icon" | "number" | "switch" | "choice" | "tap" | "cards"
  of?: string[]
  choices?: string[]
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
export const titleOf = (card: Card) => card.title ?? card.name
/** What can be called on a card, as `.icon(…)`. */
export type Extra = { name: string; doc: string; takes: Parameter[] }
type Member = { key: string; name: string }

/** What can be added, and what of the home it can be given (`CardCatalogue`). */
export type Catalogue = {
  cards: Card[]
  options: Record<string, Extra[]>
  entities: (Member & { id: string; classes: string[] })[]
  areas: Member[]
  floors: Member[]
}

export type Arg = { kind: "entity" | "area" | "floor" | "text" | "toggle" | "open"; value: string } | { kind: "number"; value: number } | { kind: "switch"; value: boolean } | { kind: "cards" }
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
  entity: "Entity", area: "Area", floor: "Floor", text: "Text", icon: "Icon", number: "Number", switch: "On", choice: "Kind", tap: "When tapped", cards: "",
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

function fieldOf(input: Input, all: Catalogue, pages: Option[]): Field {
  const picked = (kind: "entity" | "area" | "floor" | "text" | "toggle" | "open", options: Option[], from = oneOf(options)): Field => {
    const { element, value, set } = from
    return {
      element,
      arg: () => { const v = value(); return v === null ? null : { kind, value: v } },
      set: (to) => to.kind === kind && set(to.value),
    }
  }
  const members = (of: Member[]) => of.map((m) => ({ value: m.key, text: m.name }))
  const entities = (of?: string[]) =>
    all.entities.filter((e) => !of || e.classes.some((c) => of.includes(c))).map((e) => ({ value: e.key, text: `${e.name} (${e.id})` }))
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
    case "choice":
      return picked("text", (input.choices ?? []).map((c) => ({ value: c, text: c })))
    case "number": {
      const element = el("input", { type: "number", step: "any" })
      return { element, arg: () => (element.value === "" ? null : { kind: "number", value: element.valueAsNumber }), set: (to) => to.kind === "number" && ((element.valueAsNumber = to.value), true) }
    }
    case "switch": {
      // On at first: an option is added for what it does.
      const element = el("input", { type: "checkbox", role: "switch", checked: true })
      return { element, arg: () => ({ kind: "switch", value: element.checked }), set: (to) => to.kind === "switch" && ((element.checked = to.value), true) }
    }
    // Any text, since one of another set (`hue:`) is an icon too.
    case "icon":
      return picked("text", [], combo([], allIcons))
    case "text": {
      const element = el("input", { type: "text" })
      return { element, arg: () => (element.value === "" ? null : { kind: "text", value: element.value }), set: (to) => to.kind === "text" && ((element.value = to.value), true) }
    }
    case "tap": {
      const does = { toggle: picked("toggle", entities()), open: picked("open", pages) }
      const what = el("select", {}, el("option", { value: "toggle", textContent: "toggles" }), el("option", { value: "open", textContent: "opens the page" }))
      const now = () => does[what.value as keyof typeof does]
      const show = () => { for (const one of Object.values(does)) one.element!.hidden = one !== now() }
      const set = (to: Arg) => {
        if (to.kind !== "toggle" && to.kind !== "open") return false
        what.value = to.kind
        show()
        return now().set(to)
      }
      what.addEventListener("change", show)
      show()
      return { element: el("span", {}, what, " ", does.toggle.element!, does.open.element!), arg: () => now().arg(), set }
    }
  }
}

/** One for each it takes, `null` where there is none. */
export const fieldsOf = (of: { takes?: Parameter[] }, all: Catalogue, pages: Option[]) => (of.takes ?? []).map((t) => (t.input ? fieldOf(t.input, all, pages) : null))

/** `element` beside what the argument is called, or what kind it is: many of the library's are one letter. */
export const labelled = ({ name, input }: Parameter, element: HTMLElement) =>
  el("label", {}, name.length > 1 ? words(name) : input ? Labels[input.kind] : "Given", element)

/** `maxWidth` as it is read. */
const words = (name: string) => name[0].toUpperCase() + name.slice(1).replace(/[A-Z]/g, (c) => " " + c.toLowerCase())

/** A doc comment as it is read: the code and the names in it set apart. */
export const docOf = (text: string) =>
  text.split(/`([^`]+)`|\[\[([^\]]+)\]\]/).map((t, i) => (i % 3 && t ? el("span", { className: "in-code" }, t) : (t ?? "")))
