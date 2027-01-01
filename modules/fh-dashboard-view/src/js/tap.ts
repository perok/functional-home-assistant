import {
  attribute,
  effect,
  getPath,
  mergePaths,
} from "./vendor/datastar/datastar.js"

/**
 * `data-fh-tap="<node id>"`: what became of this element's own presses (ADR
 * 0019), for the element that posts. `_<id>__busy` is true while a post is out,
 * and `_<id>__error` says why the last one failed, `''` when it did not. The
 * server writes that one too, on a refusal (ADR 0024); here it is an answer that
 * is not a 200, whose body the bundle never reads, or a post that never got out.
 *
 * `"<node id> change"` for a second guarded element of a node: its busy signal is
 * `_<id>__busy_change`, so neither one's answer lifts the other's guard.
 *
 * A second press is refused while busy (`core/tap.pkl`), so there is one to
 * follow. `finished` follows an `error` too, so it says nothing of how it went.
 */
attribute({
  name: "fh-tap",
  requirement: { key: "denied", value: "must" },
  apply({ el, value }) {
    const [node, which] = value.split(" ")
    const busy = `_${node}__busy${which ? `_${which}` : ""}`
    const error = `_${node}__error`
    const heard = (e: Event) => {
      const { type, el: from, argsRaw } = (
        e as CustomEvent<{ type: string; el: Element; argsRaw: { status?: string } }>
      ).detail
      if (from !== el) return
      if (type === "started") mergePaths([[error, ""], [busy, true]])
      else if (type === "finished") mergePaths([[busy, false]])
      else if (type === "error") mergePaths([[error, `Command failed (${argsRaw.status})`]])
      else if (type === "retries-failed") mergePaths([[error, "Could not be sent"]])
    }
    // As anything a control keeps, from the start each time it appears.
    mergePaths([[busy, false], [error, ""]])
    document.addEventListener("datastar-fetch", heard)
    return () => {
      document.removeEventListener("datastar-fetch", heard)
      mergePaths([[busy, false]])
    }
  },
})

/** How long an action may take before the spinner says it is taking a while. */
const SlowMs = 300

/**
 * `data-fh-slow="<signal>"`: `<signal>_slow`, a copy that follows `SlowMs` late,
 * so a fast action never shows a spinner. Not an `animation-delay`: a theme's
 * spinner classes may change the element's box, which no delay can hold back
 * (BeerCSS's `shape` does).
 *
 * Placed before what reads the copy: an expression reading a signal first
 * creates it as `''`, which `data-attr` takes for a set attribute.
 */
attribute({
  name: "fh-slow",
  requirement: { key: "denied", value: "must" },
  apply({ value }) {
    const slow = `${value}_slow`
    const now = () => getPath(value) || false
    mergePaths([[slow, false]])
    return effect(() => {
      if (now() !== getPath(slow)) setTimeout(() => mergePaths([[slow, now()]]), SlowMs)
    })
  },
})
