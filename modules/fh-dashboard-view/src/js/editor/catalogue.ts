import type { Catalogue } from "./fields"

/** What was looked up last, whether it still holds, and how often anything was; it is looked up again where not. */
export type Kept = { catalogue: Catalogue | null; holds: boolean; looks: number }
/** How often it was, and why the last time gave none (`p.editor.build`). */
export type Looks = { looks: number; why: string | null }

/** What can be added, from the last time it was looked up until it has been again. */
export function catalogue({ ask, status }: { ask: () => Promise<Kept | null>; status: HTMLElement }) {
  let turn = 0
  let on: (found: Catalogue | string) => void = () => {}
  let last: Looks = { looks: 0, why: null }
  // What is waited for to be over, once it is told of.
  let waiting: Kept | null = null

  async function refresh() {
    const mine = ++turn
    waiting = null
    const kept = await ask()
    if (mine !== turn || !kept) return
    if (kept.catalogue) on(kept.catalogue)
    status.textContent = kept.holds ? "" : "Refreshing cards…"
    status.title = ""
    if (!kept.holds) waiting = kept
    check()
  }

  function check() {
    if (!waiting || last.looks <= waiting.looks) return
    if (last.why === null) return void refresh()
    status.textContent = "The cards could not be refreshed"
    status.title = last.why
    if (!waiting.catalogue) on(last.why)
    waiting = null
  }

  return {
    /** Told each one there is, and why there is none. */
    listen: (to: typeof on) => { on = to },
    refresh,
    looked(now: Looks) {
      last = now
      check()
    },
  }
}
