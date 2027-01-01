// `<fh-editor>`: the editor, loaded where one is shown, in a shadow root, where
// neither a morph nor the page's CSS reaches.

class FhEditor extends HTMLElement {
  // What the server says of the draft (`components/admin.pkl`).
  static observedAttributes = ["told"]
  private readonly root = this.attachShadow({ mode: "open" })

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
        tell(this.root, this.getAttribute("told"))
      },
      () => { this.root.textContent = "The editor could not be loaded. Reload the page to try again." },
    )
  }
  attributeChangedCallback() {
    // One that is not yet on the page is told as it comes.
    if (this.isConnected && !window.__FH_EDIT__)
      import("./app").then(({ tell }) => tell(this.root, this.getAttribute("told")), () => {})
  }
  disconnectedCallback() {
    void import("./app").then(({ off }) => { if (!this.isConnected) off(this.root) }, () => {})
  }
}

customElements.define("fh-editor", FhEditor)
