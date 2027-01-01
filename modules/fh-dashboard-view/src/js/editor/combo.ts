import { el } from "./dom"

export type Option = { value: string; text: string }

export const has = (text: string, find: string) => find.toLowerCase().split(/\s+/).every((word) => text.toLowerCase().includes(word))

/** Listed at once: a home has a thousand entities, and nobody reads on so far. */
const Shown = 50
let made = 0

/**
 * One of `all` by a text field: what is typed lists what has it right below, to
 * be tapped, or chosen with the arrows and Enter. Typing is no choice: what was
 * chosen stays so, and is there again once the field is left.
 */
export function combo(all: Option[]) {
  const id = `fh-combo-${++made}`
  const field = el("input", { type: "text", role: "combobox", placeholder: "Type a part of its name…", autocomplete: "off", spellcheck: false, ariaExpanded: "false", ariaAutoComplete: "list" })
  field.setAttribute("aria-controls", id)
  const list = el("div", { id, role: "listbox", hidden: true })
  const element = el("div", { className: "combo" }, field, list)
  let chosen: Option | null = null
  let found: Option[] = []
  let at = 0

  function mark(now: number) {
    at = now
    ;[...list.querySelectorAll("[role=option]")].forEach((o, i) => o.setAttribute("aria-selected", String(i === at)))
    const active = list.querySelector("[aria-selected=true]")
    if (active) field.setAttribute("aria-activedescendant", active.id)
    else field.removeAttribute("aria-activedescendant")
    active?.scrollIntoView({ block: "nearest" })
  }

  function open(find: string) {
    const starts = (o: Option) => o.text.toLowerCase().startsWith(find.toLowerCase())
    const having = all.filter((o) => has(o.text, find))
    const every = [...having.filter(starts), ...having.filter((o) => !starts(o))]
    found = every.slice(0, Shown)
    list.replaceChildren(
      ...found.map((o, i) => {
        const one = el("div", { id: `${id}-${i}`, role: "option" }, o.text)
        one.addEventListener("click", () => pick(o))
        return one
      }),
      ...(every.length ? [] : ["Nothing has that in its name"]),
      ...(every.length > Shown ? [el("small", {}, `and ${every.length - Shown} more: type more of the name`)] : []),
    )
    list.hidden = false
    field.ariaExpanded = "true"
    mark(Math.max(0, find ? 0 : found.findIndex((o) => o === chosen)))
  }

  function close() {
    list.hidden = true
    field.ariaExpanded = "false"
    field.removeAttribute("aria-activedescendant")
    field.value = chosen?.text ?? ""
  }

  function pick(o: Option) {
    chosen = o
    close()
    for (const type of ["input", "change"]) element.dispatchEvent(new Event(type, { bubbles: true }))
  }

  field.addEventListener("focus", () => { field.select(); open("") })
  // It has the focus still after one was picked.
  field.addEventListener("click", () => { if (list.hidden) open("") })
  field.addEventListener("input", () => open(field.value))
  field.addEventListener("blur", close)
  // The field's own, of its text.
  field.addEventListener("change", (e) => e.stopPropagation())
  field.addEventListener("keydown", (e) => {
    const step = { ArrowDown: 1, ArrowUp: -1 }[e.key]
    if (step) {
      if (list.hidden) open("")
      else if (found.length) mark((at + step + found.length) % found.length)
    } else if (list.hidden) return
    else if (e.key === "Escape") close()
    else if (e.key === "Enter") { if (found[at]) pick(found[at]) }
    else return
    e.preventDefault()
    e.stopPropagation()
  })
  // Or the field would be left, and the list gone, before the tap is one.
  list.addEventListener("mousedown", (e) => e.preventDefault())
  // It is in the field's label, which would put the focus back and open it.
  list.addEventListener("click", (e) => e.preventDefault())

  return {
    element,
    value: () => chosen?.value ?? null,
    set(to: string) {
      const one = all.find((o) => o.value === to)
      if (!one) return false
      chosen = one
      field.value = one.text
      return true
    },
  }
}
