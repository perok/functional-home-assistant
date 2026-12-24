// `<fh-chart>`: its `readings` attribute, drawn by ApexCharts (ADR 0032). The
// chart lives in a shadow root, where a morph never looks, over the element's
// content: an empty SVG, there only for its size. An attribute changing is how
// it hears of news.

import type ApexCharts from "apexcharts"
import type { ApexOptions } from "apexcharts"

type Point = [number, number]
type Readings = { points?: Point[]; error?: string }
type Range = { min: number; max: number }

function spanOf(points: Point[]): number {
  return points[points.length - 1][0] - points[0][0]
}

const number = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 })

const style = `
  :host{display:block}
  .box{position:relative}
  .plot{position:absolute;inset:0}
  .said{position:absolute;inset:0;display:grid;place-content:center;color:var(--fh-text-dim)}
  .said.error{color:var(--fh-error)}
  .plot>div{min-height:0!important}
  .unit{position:absolute;inset:0 auto auto 0;font-size:11px;color:var(--fh-chart-label,var(--fh-text-dim))}
  .apexcharts-tooltip.apexcharts-theme-light,
  .apexcharts-tooltip.apexcharts-theme-light .apexcharts-tooltip-title,
  .apexcharts-xaxistooltip.apexcharts-theme-light{
    background:var(--fh-surface);color:var(--fh-text);border-color:var(--fh-border);box-shadow:none}
  .apexcharts-toolbar{--apx-toolbar-bg:var(--fh-surface)}
  .apexcharts-toolbar .apexcharts-reset-icon{color:var(--fh-text-dim)}
  .plot:not(.zoomed) .apexcharts-toolbar,.apexcharts-zoom-icon{display:none}
`

class FhChart extends HTMLElement {
  static observedAttributes = ["readings", "unit", "line", "fill", "zoom"]

  private chart: ApexCharts | null = null
  private drawnAs = ""
  private span = 0
  private zoomed: Range | null = null
  private busy = false
  private stale = false

  connectedCallback() {
    void this.sync()
  }
  disconnectedCallback() {
    void this.sync()
  }
  attributeChangedCallback() {
    void this.sync()
  }

  /** One pass at a time, and one more if anything moved meanwhile: loading and
   * rendering are both async, and a chart that is asked to update while it
   * renders draws neither. */
  private async sync() {
    this.stale = true
    if (this.busy) return
    this.busy = true
    try {
      while (this.stale) {
        // A morph sets several attributes, or moves the element, in one go.
        await Promise.resolve()
        this.stale = false
        await this.pass()
      }
    } catch (e) {
      this.say("Chart unavailable", true)
      console.warn("fh-chart: could not be drawn", e)
    } finally {
      this.busy = false
    }
  }

  private async pass() {
    const readings = this.getAttribute("readings")
    if (!this.isConnected || !readings) return this.drop()
    const { points, error }: Readings = JSON.parse(readings)
    if (error || !points) return this.say("Chart unavailable", true)
    if (points.length === 0) return this.say("No readings")
    const zoom = this.getAttribute("zoom") === "true"
    // Fetched here where the page did not know it would show a chart.
    const Chart = window.fhApex ?? (await import("./chart/apex")).default
    if (this.stale) return
    const drawnAs = ["unit", "line", "fill", "zoom"].map((a) => this.getAttribute(a)).join("\n")
    const series = [{ name: "", data: points }]
    if (this.chart && drawnAs === this.drawnAs) {
      // Time moving on keeps what the viewer zoomed to; another window does not.
      const span = spanOf(points)
      const keep = Math.abs(span - this.span) <= this.span / 10 ? this.zoomed : null
      this.span = span
      await this.chart.updateSeries(series, false)
      if (keep) this.chart.zoomX(keep.min, keep.max)
      this.setZoomed(keep)
      return
    }
    this.drop()
    this.drawnAs = drawnAs
    this.span = spanOf(points)
    this.chart = new Chart(this.plot(), { ...this.options(zoom), series })
    await this.chart.render()
    this.redrawInItsFont(this.chart)
  }

  /** A chart lays itself out by its labels' size, once, and this may be the
   * first text on the page to use the font. */
  private redrawInItsFont(chart: ApexCharts) {
    const font = `11px ${getComputedStyle(this).fontFamily}`
    if (document.fonts.check(font)) return
    void document.fonts.load(font).then(
      () => {
        if (this.chart !== chart) return
        this.drawnAs = ""
        void this.sync()
      },
      () => {},
    )
  }

  private setZoomed(to: Range | null) {
    this.zoomed = to
    this.shadowRoot?.querySelector(".plot")?.classList.toggle("zoomed", to !== null)
  }

  /** Back to the empty box. */
  private drop() {
    this.chart?.destroy()
    this.chart = null
    this.zoomed = null
    this.shadowRoot?.replaceChildren(document.createElement("slot"))
  }

  /** Words where the chart would be. */
  private say(text: string, error = false) {
    this.drop()
    const said = document.createElement("span")
    said.className = error ? "said error" : "said"
    said.textContent = text
    this.box(said)
  }

  /** `over`, on top of the content, which keeps giving the card its size. */
  private box(...over: HTMLElement[]) {
    const root = this.shadowRoot ?? this.attachShadow({ mode: "open" })
    const css = document.createElement("style")
    css.textContent = style
    const box = document.createElement("div")
    box.className = "box"
    box.append(document.createElement("slot"), ...over)
    root.replaceChildren(css, box)
  }

  private plot(): HTMLElement {
    const plot = document.createElement("div")
    plot.className = "plot"
    const unit = document.createElement("span")
    unit.className = "unit"
    unit.textContent = this.getAttribute("unit")
    this.box(plot, unit)
    // A height in percent is of the parent, which must be an element.
    return plot.appendChild(document.createElement("div"))
  }

  private options(zoom: boolean): ApexOptions {
    // As many labels as the height has room for.
    const steps = Math.min(6, Math.max(1, Math.floor(this.clientHeight / 45)))
    const unit = this.getAttribute("unit")
    const line = this.getAttribute("line") || "var(--fh-chart-line,var(--fh-accent))"
    return {
      chart: {
        type: "area",
        height: "100%",
        animations: { enabled: false },
        background: "transparent",
        fontFamily: "inherit",
        foreColor: "var(--fh-chart-label,var(--fh-text-dim))",
        parentHeightOffset: 0,
        // A raw window can hold tens of thousands of readings: drawn thinned,
        // and thinned again from all of them over what is zoomed to.
        dataReducer: { enabled: true, algorithm: "lttb", targetPoints: 500, threshold: 1000 },
        zoom: { enabled: zoom, type: "x", allowMouseWheelZoom: false },
        toolbar: {
          show: zoom,
          autoSelected: "zoom",
          tools: {
            download: false,
            selection: false,
            // Dragging zooms only while its button is there; the CSS hides it.
            zoom: true,
            zoomin: false,
            zoomout: false,
            pan: false,
            reset: true,
          },
        },
        events: {
          // Both undefined when the zoom is reset, whatever the type says.
          zoomed: (_, to) => {
            this.setZoomed(to?.xaxis.min == null ? null : { ...to.xaxis })
          },
        },
      },
      colors: [line],
      fill: {
        type: "solid",
        opacity: 1,
        colors: [this.getAttribute("fill") || "var(--fh-chart-fill,transparent)"],
      },
      // A state holds until it changes, so steps, as the server draws a static one.
      stroke: { width: 2, curve: "stepline" },
      dataLabels: { enabled: false },
      grid: {
        borderColor: "var(--fh-chart-grid,var(--fh-border))",
        // With the labels' `offsetX`, takes back the fixed room the library
        // keeps left of the numbers, so they start at the card's edge under the
        // unit, as in the server's drawing of a static one.
        padding: { left: -5 },
      },
      xaxis: { type: "datetime", labels: { datetimeUTC: false }, tooltip: { enabled: false } },
      yaxis: { tickAmount: steps, labels: { offsetX: -16, formatter: (v) => (v == null ? "" : number.format(v)) } },
      tooltip: {
        x: { format: "dd MMM HH:mm" },
        y: { formatter: (v) => (v == null ? "" : number.format(v) + (unit ? ` ${unit}` : "")) },
      },
    }
  }
}

customElements.define("fh-chart", FhChart)
