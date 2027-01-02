/** What the editor says to the dashboard it previews. */
export type ToPreview =
  | { type: "fh-pick"; on: boolean }
  | { type: "fh-show"; nodeId: string | null }
  | { type: "fh-around" }
  | { type: "fh-debug" }

/** What the preview says: that it listens, and of a card that it was picked or that its line is asked for. */
export type FromPreview =
  | { type: "fh-here" }
  | { type: "fh-picked" | "fh-source"; slug: string; nodeId: string }
