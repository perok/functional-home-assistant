import type { Catalogue } from "./fields"

type From = {
  /** The last one, at once, and whether it still holds. */
  kept: () => Promise<{ catalogue: Catalogue | null; holds: boolean } | null>
  /** One that holds, or why there is none. */
  now: () => Promise<Catalogue | string>
  status: HTMLElement
}

/** What can be added, from the last time it was looked up until it has been again. */
export function catalogue({ kept, now, status }: From) {
  let turn = 0
  let on: (found: Catalogue | string) => void = () => {}

  return {
    /** Told each one there is, and why there is none. */
    listen: (to: typeof on) => { on = to },
    async refresh() {
      const mine = ++turn
      const last = await kept()
      if (mine !== turn) return
      if (last?.catalogue) on(last.catalogue)
      status.textContent = last?.holds ? "" : "Refreshing cards…"
      if (last?.holds) return
      const found = await now()
      if (mine !== turn) return
      const failed = typeof found === "string"
      status.textContent = failed ? "The cards could not be refreshed" : ""
      status.title = failed ? found : ""
      if (!failed || !last?.catalogue) on(found)
    },
  }
}
