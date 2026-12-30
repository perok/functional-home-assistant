import { type Extension, EditorState, type Text } from "@codemirror/state"
import { Decoration, type DecorationSet, type EditorView, ViewPlugin, type ViewUpdate } from "@codemirror/view"
import { Edit, Language, type Node, Parser, Query, type Tree } from "web-tree-sitter"
import engineUrl from "web-tree-sitter/web-tree-sitter.wasm?url"
import celUrl from "./grammars/cel.wasm?url"
import celColours from "./grammars/cel.scm?raw"
import pklUrl from "./grammars/pkl.wasm?url"
import pklColours from "./grammars/pkl.scm?raw"

// Ahead of Apple's own, since the first pattern to name a node wins.
const PKL_CALLS = `
(unqualifiedAccessExpr (identifier) @function (argumentList))
(qualifiedAccessExpr (identifier) @function (argumentList))
(qualifiedAccessExpr (identifier) @property)
`

/** The strings the library reads as CEL: what is passed to one of these. */
const CEL_STRINGS = `
([(unqualifiedAccessExpr (identifier) @_name (argumentList [(slStringLiteralExpr) (mlStringLiteralExpr)] @cel))
  (qualifiedAccessExpr (identifier) @_name (argumentList [(slStringLiteralExpr) (mlStringLiteralExpr)] @cel))]
 (#any-of? @_name "expr" "exprOf" "cel" "celReading"))
`

/** A class for each character from `from` on. */
type Paint = (string | undefined)[]

/** `keyword.operator` is `hl-keyword`: the colours are app.css's. */
const className = (capture: string) =>
  // What CEL's grammar calls a member, Pkl's calls a property.
  capture === "variable.member" ? "hl-property" : "hl-" + capture.split(".")[0]

function paint(query: Query, root: Node, from: number, to: number): Paint {
  const out: Paint = new Array(to - from)
  const named = new Set<number>()
  for (const { name, node } of query.captures(root, { startIndex: from, endIndex: to })) {
    if (named.has(node.id)) continue
    named.add(node.id)
    // An outer node comes before what is in it, which then paints over it.
    out.fill(className(name), Math.max(node.startIndex, from) - from, Math.max(Math.min(node.endIndex, to) - from, 0))
  }
  return out
}

/**
 * The CEL a Pkl string holds, each character where the string has it: a quote or
 * an escape is blank, and what Pkl splices in stands as one name.
 */
function celOf(string: Node): string {
  let out = ""
  const upTo = (index: number) => (out = out.padEnd(index - string.startIndex))
  for (const part of string.namedChildren) {
    upTo(part.startIndex)
    const length = part.endIndex - part.startIndex
    if (part.type === "stringInterpolation") out += "_".repeat(length)
    else if (part.type === "escapeSequence") out += /["\\]$/.test(part.text) ? part.text.slice(-1).padStart(length) : " ".repeat(length)
    else out += part.text
  }
  upTo(string.endIndex)
  return out
}

const pointAt = (doc: Text, index: number) => {
  const line = doc.lineAt(index)
  return { row: line.number - 1, column: index - line.from }
}

const marks = new Map<string, Decoration>()
const mark = (cls: string) => {
  let found = marks.get(cls)
  if (!found) marks.set(cls, (found = Decoration.mark({ class: cls })))
  return found
}

const engine = Parser.init({ locateFile: () => engineUrl })
const pklLanguage = engine.then(() => Language.load(pklUrl))
const parser = (language: Language) => new Parser().setLanguage(language)

/** `read` of the tree of `text`, which is gone after. */
export async function withPklTree<A>(text: string, read: (root: Node) => A): Promise<A> {
  const pkl = parser(await pklLanguage)
  const tree = pkl.parse(text)!
  try {
    return read(tree.rootNode)
  } finally {
    tree.delete()
    pkl.delete()
  }
}

/** Pkl, and the CEL in it, coloured by their grammars. */
export async function pklHighlighting(): Promise<Extension> {
  const [pkl, cel] = await Promise.all([pklLanguage, engine.then(() => Language.load(celUrl))])
  const pklParser = parser(pkl)
  const celParser = parser(cel)
  const pklQuery = new Query(pkl, PKL_CALLS + pklColours)
  const celQuery = new Query(cel, celColours)
  const celStrings = new Query(pkl, CEL_STRINGS)

  const parse = (doc: Text, was?: Tree) => {
    // Null only for a parser with no language, or one that was cancelled.
    const tree = pklParser.parse(doc.toString(), was)!
    was?.delete()
    return tree
  }

  const decorate = (tree: Tree, view: EditorView): DecorationSet => {
    const ranges = []
    for (const { from, to } of view.visibleRanges) {
      const out = paint(pklQuery, tree.rootNode, from, to)
      for (const { name, node } of celStrings.captures(tree.rootNode, { startIndex: from, endIndex: to })) {
        if (name !== "cel") continue
        const expr = celParser.parse(celOf(node))!
        const inner = paint(celQuery, expr.rootNode, 0, node.endIndex - node.startIndex)
        expr.delete()
        for (const part of node.namedChildren) {
          if (part.type === "stringInterpolation") continue
          for (let i = Math.max(part.startIndex, from); i < Math.min(part.endIndex, to); i++)
            out[i - from] = inner[i - node.startIndex] ?? "hl-embedded"
        }
      }
      for (let i = 0, start = 0; i < out.length; i = start) {
        while (start < out.length && out[start] === out[i]) start++
        const cls = out[i]
        if (cls) ranges.push(mark(cls).range(from + i, from + start))
      }
    }
    return Decoration.set(ranges)
  }

  const highlighter = ViewPlugin.fromClass(
    class {
      tree: Tree
      decorations: DecorationSet

      constructor(view: EditorView) {
        this.tree = parse(view.state.doc)
        this.decorations = decorate(this.tree, view)
      }

      update(update: ViewUpdate) {
        if (update.docChanged) {
          const { startState, state, changes } = update
          // In order, so what is before a change is already as it will be.
          changes.iterChanges((fromA, toA, fromB, toB) => {
            const start = pointAt(state.doc, fromB)
            const [was, end] = [pointAt(startState.doc, fromA), pointAt(startState.doc, toA)]
            this.tree.edit(
              new Edit({
                startIndex: fromB,
                oldEndIndex: fromB + (toA - fromA),
                newEndIndex: toB,
                startPosition: start,
                oldEndPosition: {
                  row: start.row + (end.row - was.row),
                  column: end.row === was.row ? start.column + (toA - fromA) : end.column,
                },
                newEndPosition: pointAt(state.doc, toB),
              }),
            )
          })
          this.tree = parse(state.doc, this.tree)
        }
        if (update.docChanged || update.viewportChanged) this.decorations = decorate(this.tree, update.view)
      }

      destroy() {
        this.tree.delete()
      }
    },
    { decorations: (plugin) => plugin.decorations },
  )

  const comments = { commentTokens: { line: "//", block: { open: "/*", close: "*/" } } }
  return [highlighter, EditorState.languageData.of(() => [comments])]
}
