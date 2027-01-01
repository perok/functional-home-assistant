// `<fh-editor>`: the editor, loaded where one is shown, in a shadow root, where
// neither a morph nor the page's CSS reaches.

class FhEditor extends HTMLElement {
  private readonly root = this.attachShadow({ mode: "open" })

  connectedCallback() {
    import("./app").then(
      ({ on }) => { if (this.isConnected) on(this.root) },
      () => { this.root.textContent = "The editor could not be loaded. Reload the page to try again." },
    )
  }
  disconnectedCallback() {
    void import("./app").then(({ off }) => { if (!this.isConnected) off(this.root) }, () => {})
  }
}

customElements.define("fh-editor", FhEditor)
