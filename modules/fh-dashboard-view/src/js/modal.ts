import { attribute } from "./vendor/datastar/datastar.js"

/**
 * `data-fh-modal="'<id>'"`: while this element is on the page nothing beside it in
 * the page card can be reached, and the focus is in its `<dialog>` (ADR 0002).
 * By the element's presence rather than a variable's value, so a name nothing
 * answers cannot lock the page.
 *
 * The toasts and banners stand outside the page card and stay reachable, which
 * is why this is not `showModal()`: that blocks the whole document, and a popup
 * in the first paint would wait for a script to open it.
 *
 * The value makes a morph of one popup into another start again. What is
 * blocked carries `data-preserve-attr="inert"` (`base/frame.pkl`), or a repaint
 * would lift it.
 */
attribute({
  name: "fh-modal",
  requirement: { key: "denied", value: "must" },
  apply({ el }) {
    const dialog = el.querySelector("dialog")
    if (blocked.length === 0) {
      const from = document.activeElement
      opener = from instanceof HTMLElement && from !== document.body ? from : null
      openerId = opener?.closest("[id]")?.id ?? ""
      blocked = beside(el)
      for (const b of blocked) b.inert = true
    }
    open++
    dialog?.focus({ preventScroll: true })
    return () => {
      open--
      // Another popup may be taking this one's place in the same patch.
      queueMicrotask(release)
    }
  },
})

let open = 0
let blocked: HTMLElement[] = []
let opener: HTMLElement | null = null
/** A patch may have replaced the opener: its node is found again by id. */
let openerId = ""

function beside(el: Element): HTMLElement[] {
  let at: Element = el
  while (at.parentElement && at.parentElement.id !== "root") at = at.parentElement
  return Array.from(at.parentElement?.children ?? []).filter(
    (c): c is HTMLElement => c !== at && c instanceof HTMLElement,
  )
}

function release() {
  if (open > 0) return
  for (const b of blocked) b.inert = false
  blocked = []
  const back = opener?.isConnected ? opener : document.getElementById(openerId)
  opener = null
  openerId = ""
  back?.focus({ preventScroll: true })
}
