// `<fh-editor>`: the editor, loaded where one is shown, in a shadow root, where
// neither a morph nor the page's CSS reaches.

export class FhEditor extends HTMLElement {
  // What the server says of the draft, and the files there are (`components/admin.pkl`).
  static observedAttributes = ["told", "files"]
  private readonly root = this.attachShadow({ mode: "open" })
  private pressing: Promise<unknown> = Promise.resolve()

  /** Has the server do `name`, by the press the card's template has for it; what it gave back, none where it
   *  was refused, which the page says. One at a time: a second press of an element takes the first's answer from it. */
  command<T>(name: string, input: object): Promise<T | null> {
    const pressed = this.pressing.then(() => new Promise<T | null>((done) => {
      const heard = (e: Event) => {
        const { type, el } = (e as CustomEvent<{ type: string; el: Element }>).detail
        if (el !== this || type !== "finished") return
        document.removeEventListener("datastar-fetch", heard)
        const output = this.getAttribute("output")
        done(output ? JSON.parse(output) : null)
      }
      document.addEventListener("datastar-fetch", heard)
      this.dispatchEvent(new CustomEvent("fh-" + name, { detail: input }))
    }))
    this.pressing = pressed
    return pressed
  }

  connectedCallback() {
    // Or it would show itself in its own preview, and so on.
    if (window.__FH_EDIT__) {
      this.root.textContent = "The editor is not shown in its own preview."
      return
    }
    import("./app").then(
      ({ on, tell }) => {
        if (!this.isConnected) return
        on(this.root)
        this.say(tell)
      },
      () => { this.root.textContent = "The editor could not be loaded. Reload the page to try again." },
    )
  }
  attributeChangedCallback() {
    // One that is not yet on the page is told as it comes.
    if (this.isConnected && !window.__FH_EDIT__)
      import("./app").then(({ tell }) => this.say(tell), () => {})
  }
  private say(tell: typeof import("./app").tell) {
    tell(this.root, this.getAttribute("told"), this.getAttribute("files"))
  }
  disconnectedCallback() {
    void import("./app").then(({ off }) => { if (!this.isConnected) off(this.root) }, () => {})
  }
}

customElements.define("fh-editor", FhEditor)
