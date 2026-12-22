# Plan: the site's theme and minifying happen at compile, not in the JSON

Today `Site.wearing` writes the site's theme into each dashboard's JSON, and
`Minifier` rewrites each dashboard's JSON, both before `.as[Dashboard]`. So the
decoded `Dashboard` looks authored with a theme its author never set, the
minifier is a JSON rewrite, and every dashboard holds its own copy of the
minified theme. ADR 0021 (theme on the wire once) and ADR 0032 (the minifier)
describe the current order.

## End state

- **Decode only decodes.** `Dashboard.theme: Option[Theme]`, `None` where the
  author set none. The site's theme decodes once into `Site.Decoded.theme:
  Option[Theme]`; a site theme that does not decode is a site-shape error
  (it comes from the library's typed `Theme`, so it is a library bug, not an
  author's).
- **Compile resolves the theme.** `Dashboard.validated(siteTheme, …)` wears
  `theme.getOrElse(siteTheme)`: the classes it rewrites templates with, the
  class errors `Validate` reports, and `Ready.Dashboard.theme` all read that
  one resolved theme. `Validated` keeps it as `worn`, unminified, beside the
  authored `dashboard`.
- **Minify typed pieces, once per site.** `Minifier` takes validated
  dashboards, not JSON: the distinct pieces (the base css, each card's css and
  script, the theme's styles and inline scripts) across the whole site in one
  batch, then each `Ready` gets its pieces replaced. One minified theme value is
  shared by every dashboard wearing it. A piece that fails still fails only the
  dashboards that use it, naming where.
- **Reuse compares what the author wrote.** The unchanged-dashboard check
  (`live`) compares the authored `dashboard` and `worn`, before validation and
  before minifying, so an unchanged dashboard costs neither.
- **A dashboard pushed alone** wears `LiveSite.theme`, now `Option[Theme]`,
  through the same `validated` and the same minifier.

## Steps

1. Wire `theme: Option[Theme]`; `validated(siteTheme)`; `Validated.worn`;
   `Ready` from the resolved theme. `Site.wearing` deleted; `PklFixture` and
   `TestServer` pass the site theme to `validated`.
2. `Minifier` over `Validated` (`piecesOf`/`rewrite` on `Ready`), `prepare`
   folded into the one site batch; `DashboardBuild.decode` no longer minifies.
   `Site.decode` order: decode all, reuse or validate each, minify the site.
3. Push paths (`/system/push` alone and site) through the same steps.
4. Docs: ADR 0021, ADR 0032, the architecture doc, the module `CLAUDE.md`
   rows for `Minifier` and `site.pkl`.

## Tests the plan changes

`SiteThemeSuite` reads the worn theme from `Validated.worn` instead of
`dashboard.theme`; `MinifierSuite` drives typed dashboards instead of JSON. The
properties each checks stay as they are.
