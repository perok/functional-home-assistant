// Edit-mode overlay for the dashboard preview: hovering a live node
// (.fh-cell[id]) reveals a toolbar. "Go to line" asks the parent editor for the
// line that makes it; "debug" fetches its live entity data into a tooltip.
// Injected into the dashboard page only under ?edit=1, reading window.__FH_EDIT__.
(function () {
  const cfg = window.__FH_EDIT__
  if (!cfg) return

  const bar = document.createElement("div")
  bar.id = "fh-edit-bar"
  bar.innerHTML = '<button data-a="source">go to line</button><button data-a="debug">debug</button>'
  const tip = document.createElement("pre")
  tip.id = "fh-edit-tip"
  document.body.appendChild(bar)
  document.body.appendChild(tip)

  let cur = null
  function anchor(el) {
    const r = el.getBoundingClientRect()
    bar.style.display = "flex"
    bar.style.left = (r.left + scrollX) + "px"
    // Over the card, or under one that has no room above it.
    const foot = r.top < bar.offsetHeight ? r.bottom + bar.offsetHeight : r.top
    bar.style.top = (foot + scrollY) + "px"
  }

  document.addEventListener("mouseover", (e) => {
    const cell = e.target.closest(".fh-cell[id]")
    if (!cell || cell === cur) return
    if (cur) cur.classList.remove("fh-edit-hl")
    cur = cell
    cell.classList.add("fh-edit-hl")
    anchor(cell)
  })

  document.documentElement.addEventListener("mouseleave", () => {
    if (cur) cur.classList.remove("fh-edit-hl")
    cur = null
    bar.style.display = "none"
  })

  bar.addEventListener("mousedown", (e) => e.preventDefault())
  bar.addEventListener("click", (e) => {
    const a = e.target.getAttribute && e.target.getAttribute("data-a")
    if (!a || !cur) return
    const id = cur.id
    if (a === "source") {
      parent.postMessage({ type: "fh-source", nodeId: id, slug: cfg.slug }, location.origin)
    } else if (a === "debug") {
      fetch(cfg.base + "edit/node/" + cfg.slug + "/" + encodeURIComponent(id) + "/debug")
        .then((r) => r.json())
        .then((d) => {
          tip.textContent = (d && d.length) ? JSON.stringify(d, null, 2) : "(no entities bound to " + id + ")"
          const r = cur.getBoundingClientRect()
          tip.style.left = (r.left + scrollX) + "px"
          tip.style.top = (r.bottom + scrollY + 4) + "px"
          tip.style.display = "block"
        })
        .catch((err) => { tip.textContent = "debug error: " + err; tip.style.display = "block" })
    }
  })

  document.addEventListener("click", (e) => {
    if (e.target.closest("#fh-edit-bar") || e.target.closest("#fh-edit-tip")) return
    tip.style.display = "none"
  })
})()
