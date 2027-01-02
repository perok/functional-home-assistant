// Edit-mode overlay for the dashboard preview: hovering a live node
// (.fh-cell[id]) reveals a toolbar. "Go to line" asks the parent editor for the
// line that makes it; "debug" fetches its live entity data into a tooltip.
// While the editor has it picking, a tap does that and does not press the card,
// and the toolbar is the editor's own: here it would cover the next card.
// The editor may say it is another card that is picked.
// Injected into the dashboard page only under ?edit=1, reading window.__FH_EDIT__.
// A classic script: besides types it may import only its own stylesheet, as text.
import css from "./overlay.css?inline"
import type { FromPreview, ToPreview } from "./messages"

declare global {
  interface Window {
    __FH_EDIT__?: { slug: string; base: string }
  }
}

function overlay(cfg: NonNullable<Window["__FH_EDIT__"]>) {
  const bar = document.createElement("div")
  bar.id = "fh-edit-bar"
  bar.innerHTML = '<button data-a="source">go to line</button><button data-a="debug">debug</button>'
  const tip = document.createElement("pre")
  tip.id = "fh-edit-tip"
  document.body.appendChild(bar)
  document.body.appendChild(tip)
  document.head.appendChild(document.createElement("style")).textContent = css
  // A rule and not a class: what the server sends next would take that away.
  const outline = document.head.appendChild(document.createElement("style"))

  let picking = false
  // Its id: the element may be another by the time it is asked for.
  let cur: string | null = null
  const cell = () => (cur ? document.getElementById(cur) : null)
  function anchor() {
    const el = cell()
    bar.style.display = "none"
    if (!el || picking) return
    const r = el.getBoundingClientRect()
    bar.style.display = "flex"
    bar.style.left = (r.left + scrollX) + "px"
    // Over the card, or under one that has no room above it.
    const foot = r.top < bar.offsetHeight ? r.bottom + bar.offsetHeight : r.top
    bar.style.top = (foot + scrollY) + "px"
  }

  function show(id: string | null) {
    if (id === cur) return
    cur = id
    tip.style.display = "none"
    outline.textContent = id ? "#" + CSS.escape(id) + " { outline: 2px solid #3b82f6 !important; outline-offset: -2px }" : ""
    anchor()
  }
  const say = (message: FromPreview) => parent.postMessage(message, location.origin)
  const tell = (type: "fh-picked" | "fh-source", nodeId: string) => say({ type, nodeId, slug: cfg.slug })
  const cellOf = (el: EventTarget | null | undefined) =>
    el instanceof Element ? el.closest(".fh-cell[id]") : null

  /** The card tapped. A disabled button sends no click, so the card around it has it (`overlay.css`). */
  function tapped({ target, clientX: x, clientY: y }: MouseEvent) {
    const cell = cellOf(target)
    const off = [...(cell?.querySelectorAll(".fh-cell[id]:disabled") ?? [])].find((el) => {
      const r = el.getBoundingClientRect()
      return x >= r.left && x < r.right && y >= r.top && y < r.bottom
    })
    return off ?? cell
  }

  document.addEventListener("mouseover", (e) => {
    const over = cellOf(e.target)
    if (over && !picking) show(over.id)
  })

  function pick(el: Element | null) {
    if (!el) return
    show(el.id)
    tell("fh-picked", el.id)
  }
  addEventListener("message", (e) => {
    if (e.source !== parent || e.origin !== location.origin) return
    const said: ToPreview = e.data
    if (said.type === "fh-pick") {
      picking = said.on
      document.documentElement.classList.toggle("fh-picking", picking)
      show(null)
    } else if (said.type === "fh-show") {
      show(said.nodeId)
      cell()?.scrollIntoView({ block: "nearest" })
    } else if (said.type === "fh-around") pick(cellOf(cell()?.parentElement))
    else if (said.type === "fh-debug") debug()
  })
  say({ type: "fh-here" })

  // What is picked can come, go or change its size with what the server sends.
  let due = false
  new MutationObserver(() => {
    if (!cur || due) return
    due = true
    requestAnimationFrame(() => { due = false; anchor() })
  }).observe(document.body, { childList: true, subtree: true })
  // First of all listeners. Scrolling is the browser's own, and goes on.
  for (const type of ["pointerdown", "pointerup", "mousedown", "mouseup", "touchstart", "touchend", "click"])
    addEventListener(type, (e) => {
      if (!picking || bar.contains(e.target as Node) || tip.contains(e.target as Node)) return
      e.stopImmediatePropagation()
      if (type !== "click") return
      e.preventDefault()
      pick(tapped(e as MouseEvent))
    }, true)

  document.documentElement.addEventListener("mouseleave", () => {
    if (!picking) show(null)
  })

  bar.addEventListener("mousedown", (e) => e.preventDefault())
  bar.addEventListener("click", (e) => {
    const a = e.target instanceof Element ? e.target.getAttribute("data-a") : null
    if (!cur) return
    if (a === "source") tell("fh-source", cur)
    else if (a === "debug") debug()
  })

  function debug() {
    const id = cur
    if (!id) return
    fetch(cfg.base + "edit/node/" + cfg.slug + "/" + encodeURIComponent(id) + "/debug")
      .then((r) => r.json())
      .then((d) => {
        tip.textContent = (d && d.length) ? JSON.stringify(d, null, 2) : "(no entities bound to " + id + ")"
        const r = cell()?.getBoundingClientRect()
        if (!r || id !== cur) return
        tip.style.left = (r.left + scrollX) + "px"
        tip.style.top = (r.bottom + scrollY + 4) + "px"
        tip.style.display = "block"
      })
      .catch((err) => { tip.textContent = "debug error: " + err; tip.style.display = "block" })
  }

  document.addEventListener("click", (e) => {
    if (bar.contains(e.target as Node) || tip.contains(e.target as Node)) return
    tip.style.display = "none"
  })
}

if (window.__FH_EDIT__) overlay(window.__FH_EDIT__)
