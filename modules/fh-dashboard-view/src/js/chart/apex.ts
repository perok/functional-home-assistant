// Line and area charts and zooming, and nothing else of ApexCharts. A page that
// opens on a chart loads this ahead of its own module (`PageShell.moduleTags`),
// and a chart drawn in the first frame cannot wait for an `import()`: hence the
// global, which `chart.ts` reads first.
import ApexCharts from "apexcharts/core"
import "apexcharts/line"
import "apexcharts/features/toolbar"

declare global {
  interface Window {
    fhApex?: typeof ApexCharts
  }
}

window.fhApex = ApexCharts
export default ApexCharts
