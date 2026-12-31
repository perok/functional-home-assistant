import css from "./editor.css?inline"
import html from "./editor.html?raw"

/** All of the editor. A page has one, whichever element shows it, so what is written in it stays while the page shows another. */
export const tree = document.createElement("div")
tree.id = "fh-tree"
tree.innerHTML = `<style>${css}</style>${html}`

/** The element of the editor called `id`. */
export const part = <E extends HTMLElement>(id: string) => tree.querySelector("#" + id) as E
