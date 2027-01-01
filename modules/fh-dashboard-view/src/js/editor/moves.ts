import type { Node } from "web-tree-sitter"

/** What to put in place of `from` to `to`, and where the card starts then. */
export type Move = { from: number; to: number; insert: string; at: number }

/** `why` is said where a card can go neither way. */
export type Moves = { up: Move | null; down: Move | null; why: string | null }

const refused = (why: string): Moves => ({ up: null, down: null, why })

/** What puts something in a list, in the grammar's words. */
const ITEMS = ["objectElement", "objectSpread", "forGenerator", "whenGenerator"]
const COMMENTS = ["lineComment", "blockComment", "docComment"]

/** What makes the card more than once, or could: an edit of it is one of all. */
function madeOften(item: Node): string | null {
  for (let node = item.parent; node; node = node.parent) {
    if (node.type === "forGenerator") return "It is written in a loop, so moving it would move it in every round."
    if (node.type === "functionLiteralExpr") return "It is written in a function, so moving it would move it wherever that is used."
    if (node.type === "classMethod" || node.type === "objectMethod") {
      const name = node.namedChildren.find((n) => n.type === "methodHeader")?.namedChildren.find((n) => n.type === "identifier")?.text
      return `It is written in the function ${name}, so moving it would move it wherever that is used.`
    }
  }
  return null
}

/** What stands after `item`, where that is nothing but a comment. */
const lineEnd = (text: string, item: Node) => /^[ \t]*(\/\/.*)?(?=\r?\n|$)/.exec(text.slice(item.endIndex))

/** `item` with the comments that are about it: those right above it, and with `trailing` the one after it. */
function whole(text: string, item: Node, trailing: boolean) {
  let { startIndex: from, endIndex: to } = item
  for (let c = item.previousNamedSibling; c && COMMENTS.includes(c.type); c = c.previousNamedSibling) {
    const ownLine = /(^|\n)[ \t]*$/.test(text.slice(0, c.startIndex))
    if (!ownLine || !/^[ \t]*\r?\n?[ \t]*$/.test(text.slice(c.endIndex, from))) break
    from = c.startIndex
  }
  if (trailing) to += lineEnd(text, item)![0].trimEnd().length
  return { from, to }
}

/** `first` and `second` in each other's place, what stands between them left where it is. */
function swapped(text: string, first: Node, second: Node, card: Node): Move {
  // Else a comment would take in what comes to stand after it.
  const trailing = !!lineEnd(text, first) && !!lineEnd(text, second)
  const [a, b] = [whole(text, first, trailing), whole(text, second, trailing)]
  const between = text.slice(a.to, b.from)
  // Nothing need stand after a loop's `}`.
  const apart = /[\n;]/.test(between) ? between : "; "
  const [one, two] = [text.slice(a.from, a.to), text.slice(b.from, b.to)]
  return {
    from: a.from,
    to: b.to,
    insert: two + apart + one,
    at: a.from + (card === first ? two.length + apart.length + card.startIndex - a.from : card.startIndex - b.from),
  }
}

/** Where the item of a list that starts at `at` can go, in the text `root` is the tree of. */
export function movesOf(root: Node, text: string, at: number): Moves {
  let found: Node | null = root.descendantForIndex(at)
  while (found && !(found.type === "objectElement" && found.startIndex === at)) found = found.parent
  const list = found?.parent
  if (!found || !list) return refused("It is no item of a list.")
  if (list.hasError) return refused("The text around it is not finished.")
  const often = madeOften(found)
  if (often) return refused(often)
  const items = list.namedChildren.filter((n) => ITEMS.includes(n.type))
  const here = items.findIndex((n) => n.startIndex === at)
  const card = items[here]
  if (items.length === 1) return refused("It is the only one in its list.")
  const [before, after] = [items[here - 1], items[here + 1]]
  return {
    up: before ? swapped(text, before, card, card) : null,
    down: after ? swapped(text, card, after, card) : null,
    why: null,
  }
}
