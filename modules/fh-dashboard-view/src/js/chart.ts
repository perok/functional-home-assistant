// `<fh-chart>`: ApexCharts over the drawing the server sent (ADR 0032). The
// server's SVG is its content and stays on screen until the library has
// loaded, and for good if it cannot; the chart then lives in a shadow root,
// where a morph never looks. An attribute changing is how it hears of news.

import type ApexCharts from "apexcharts"
import type { ApexOptions } from "apexcharts"

type Point = [number, number]
type Range = { min: number; max: number }

// Fetched by the first chart on the page, so a page without one pays nothing.
async function library(zoom: boolean): Promise<typeof ApexCharts> {
  const [chart] = await Promise.all([
    import("./chart/apex"),
    zoom ? import("./chart/zoom") : undefined,
  ])
  return chart.default
}

function spanOf(points: Point[]): number {
  return points[points.length - 1][0] - points[0][0]
}

const number = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 })

const style = `
  :host{display:block}
  .box{position:relative}
  .plot{position:absolute;inset:0}
  .box:not(.drawn)>:is(.plot,.unit),.box.drawn>slot{visibility:hidden}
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
      this.drop()
      console.warn("fh-chart: keeping the server's drawing", e)
    } finally {
      this.busy = false
    }
  }

  private async pass() {
    const points = this.points()
    // No readings is also what a failed fetch sends: its label is the content.
    if (!this.isConnected || points.length === 0) return this.drop()
    const zoom = this.getAttribute("zoom") === "true"
    const Chart = await library(zoom)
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
    const plot = this.plot()
    this.chart = new Chart(plot, { ...this.options(zoom), series })
    await this.chart.render()
    plot.closest(".box")?.classList.add("drawn")
  }

  private setZoomed(to: Range | null) {
    this.zoomed = to
    this.shadowRoot?.querySelector(".plot")?.classList.toggle("zoomed", to !== null)
  }

  private points(): Point[] {
    const readings = this.getAttribute("readings")
    return readings ? JSON.parse(readings).points : []
  }

  /** Back to the server's drawing. */
  private drop() {
    this.chart?.destroy()
    this.chart = null
    this.zoomed = null
    this.shadowRoot?.replaceChildren(document.createElement("slot"))
  }

  /** Over the server's drawing, which stays, hidden once the chart is drawn: it
   * is what gives the card its size (in a popup its width too), so taking over
   * moves nothing. */
  private plot(): HTMLElement {
    const root = this.shadowRoot ?? this.attachShadow({ mode: "open" })
    const css = document.createElement("style")
    css.textContent = style
    const box = document.createElement("div")
    box.className = "box"
    const plot = document.createElement("div")
    plot.className = "plot"
    const unit = document.createElement("span")
    unit.className = "unit"
    unit.textContent = this.getAttribute("unit")
    box.append(document.createElement("slot"), plot, unit)
    root.replaceChildren(css, box)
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
      // A state holds until it changes, so steps, as the server draws it.
      stroke: { width: 2, curve: "stepline" },
      dataLabels: { enabled: false },
      grid: {
        borderColor: "var(--fh-chart-grid,var(--fh-border))",
        // With the labels' `offsetX`, takes back the fixed room the library
        // keeps left of the numbers, so they start at the card's edge under the
        // unit, as in the server's drawing.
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
