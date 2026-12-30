// For `MovesSuite`: each text of the JSON on stdin with `‸` where a card
// starts, answered by the text with the card moved up, and down, or by why not.
import { readFileSync } from "node:fs"
import { Language, Parser } from "web-tree-sitter"
import { movesOf } from "../../../js/editor/moves.ts"

await Parser.init()
const grammar = new URL("../../../js/editor/grammars/pkl.wasm", import.meta.url)
const pkl = new Parser().setLanguage(await Language.load(readFileSync(grammar)))

const answers = JSON.parse(readFileSync(0, "utf8")).map((marked) => {
  const at = marked.indexOf("‸")
  const text = marked.replace("‸", "")
  const moves = movesOf(pkl.parse(text).rootNode, text, at)
  const done = (move) => {
    if (!move) return null
    const moved = text.slice(0, move.from) + move.insert + text.slice(move.to)
    if (pkl.parse(moved).rootNode.hasError) return "does not parse: " + moved
    return moved.slice(0, move.at) + "‸" + moved.slice(move.at)
  }
  return { up: done(moves.up), down: done(moves.down), why: moves.why }
})
console.log(JSON.stringify(answers))
