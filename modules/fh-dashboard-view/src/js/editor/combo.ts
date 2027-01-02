import { el } from "./dom"

/** `also` is searched as well, `glyph` is drawn before the text, and `drawn` in its place in the list. */
export type Option = { value: string; text: string; also?: string[]; glyph?: string; drawn?: () => (Node | string)[] }

export const has = (text: string, find: string) => find.toLowerCase().split(/\s+/).every((word) => text.toLowerCase().includes(word))

/** Listed at once: a home has a thousand entities, and nobody reads on so far. */
const Shown = 50
let made = 0

/** What is before every name says nothing of which. */
const sought = (typed: string) => typed.replace(/^mdi[:-]/, "")

/**
 * One of `all` by a text field: what is typed lists what has it right below, to
 * be tapped, or chosen with the arrows and Enter. Typing is no choice: what was
 * chosen stays so, and is there again once the field is left.
 *
 * With `later` it is a field for any text, and what is typed is what is given:
 * the list, which comes once the field is used, only proposes.
 */
export function combo(all: Option[], later?: () => Promise<Option[]>) {
  const id = `fh-combo-${++made}`
  const field = el("input", { type: "text", role: "combobox", placeholder: later ? "mdi:fan" : "Type a part of its name…", autocomplete: "off", spellcheck: false, ariaExpanded: "false", ariaAutoComplete: "list" })
  field.setAttribute("aria-controls", id)
  const list = el("div", { id, role: "listbox", hidden: true })
  const note = el("small", { hidden: true }, "Only mdi: icons can be drawn")
  const element = el("div", { className: "combo" }, field, list, note)
  let chosen: Option | null = null
  let found: Option[] = []
  let at = 0
  let typed = false

  function mark(now: number) {
    at = now
    ;[...list.querySelectorAll("[role=option]")].forEach((o, i) => o.setAttribute("aria-selected", String(i === at)))
    const active = list.querySelector("[aria-selected=true]")
    if (active) field.setAttribute("aria-activedescendant", active.id)
    else field.removeAttribute("aria-activedescendant")
    active?.scrollIntoView({ block: "nearest" })
  }

  function open(find: string) {
    if (later && !all.length) return
    find = sought(find)
    const named = (o: Option) => (o.text.toLowerCase().startsWith(find.toLowerCase()) ? 0 : has(o.text, find) ? 1 : 2)
    const every = all.filter((o) => has([o.text, ...(o.also ?? [])].join(" "), find)).sort((a, b) => named(a) - named(b))
    found = every.slice(0, Shown)
    list.replaceChildren(
      ...found.map((o, i) => {
        // Why it is offered, where its name does not say.
        const by = has(o.text, find) ? undefined : o.also?.find((a) => has(a, find))
        const one = el("div", { id: `${id}-${i}`, role: "option" }, ...(o.glyph ? [el("i", { ariaHidden: "true" }, o.glyph)] : []), ...(o.drawn?.() ?? [later ? o.value : o.text]), by ? ` (${by})` : "")
        one.addEventListener("click", () => pick(o))
        return one
      }),
      ...(every.length ? [] : ["Nothing has that in its name"]),
      ...(every.length > Shown ? [el("small", {}, `and ${every.length - Shown} more: type more of the name`)] : []),
    )
    list.hidden = false
    note.hidden = true
    field.ariaExpanded = "true"
    // Enter takes what is typed, until one of them is gone to.
    mark(later ? -1 : Math.max(0, find ? 0 : found.findIndex((o) => o === chosen)))
  }

  function told() {
    note.hidden = !later || !field.value || /^mdi[:-]/.test(field.value)
  }

  function close() {
    list.hidden = true
    told()
    field.ariaExpanded = "false"
    field.removeAttribute("aria-activedescendant")
    if (!later) field.value = chosen?.text ?? ""
  }

  function pick(o: Option) {
    chosen = o
    if (later) field.value = o.value
    close()
    for (const type of ["input", "change"]) element.dispatchEvent(new Event(type, { bubbles: true }))
  }

  function propose() {
    // All of it typed out, and the list would only be in the way.
    if (typed && all.some((o) => o.value === field.value)) close()
    else open(field.value)
  }

  field.addEventListener("focus", () => {
    field.select()
    typed = false
    if (!later) return open("")
    propose()
    if (all.length) return
    later().then((found) => {
      all = found
      if (field.matches(":focus")) propose()
    }, console.warn)
  })
  // It has the focus still after one was picked.
  field.addEventListener("click", () => { if (list.hidden) open(later ? field.value : "") })
  field.addEventListener("input", () => { typed = true; later ? propose() : open(field.value) })
  field.addEventListener("blur", close)
  // The field's own, of its text.
  if (!later) field.addEventListener("change", (e) => e.stopPropagation())
  field.addEventListener("keydown", (e) => {
    const step = { ArrowDown: 1, ArrowUp: -1 }[e.key]
    if (step) {
      if (list.hidden) open(later ? field.value : "")
      else if (found.length) mark((Math.max(at, step < 0 ? 0 : -1) + step + found.length) % found.length)
    } else if (list.hidden) return
    else if (e.key === "Escape") close()
    else if (e.key === "Enter" && later && at < 0) return close()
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
    /** None is chosen, and `text` says what there is instead. */
    other(text: string) {
      chosen = null
      field.value = ""
      field.placeholder = text
      field.className = "other"
    },
    value: () => (later ? field.value || null : (chosen?.value ?? null)),
    set(to: string) {
      if (later) {
        field.value = to
        told()
        return true
      }
      const one = all.find((o) => o.value === to)
      if (!one) return false
      chosen = one
      field.value = one.text
      return true
    },
  }
}
