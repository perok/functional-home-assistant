package fh.view.runtime

import fh.view.model.{CardScript, ChromeColors, Theme, ThemeClasses}

/** A theme as its pages are served it. The build makes one per distinct theme
  * and every dashboard wearing it holds that one (ADR 0021), so what follows
  * from the theme alone is worked out here, not per [[Renderer]].
  *
  * @param authored
  *   as written, which is what a reload compares
  * @param styles
  *   `authored`'s, minified
  * @param inlineScripts
  *   `authored`'s, minified
  */
final class CompiledTheme private (
    val authored: Theme,
    val styles: String,
    val inlineScripts: List[String]
) {
  def classes: ThemeClasses = authored.classes
  def stylesheets: List[String] = authored.stylesheets
  def deferredStylesheets: List[String] = authored.deferredStylesheets
  def scripts: List[String] = authored.scripts

  val tokensTag: String = {
    def vars(tokens: Map[String, String]): String =
      tokens.toList
        .sortBy(_._1)
        .map { case (name, value) => s"--$name:$value;" }
        .mkString
    CompiledTheme.styleTag(
      Renderer.TokensStyleId,
      if (authored.tokens.isEmpty) ""
      else s":root{color-scheme:light dark;${vars(authored.tokens)}}",
      if (authored.tokensDark.isEmpty) ""
      else
        s"@media (prefers-color-scheme:dark){:root{${vars(authored.tokensDark)}}}"
    )
  }

  val stylesTag: String =
    CompiledTheme.styleTag(Renderer.ThemeStyleId, styles)

  /** In an element of their own, so a head patch replaces them;
    * `display:contents` lays them out as if unwrapped.
    */
  val bannersTag: String = classes.rewriteTemplate(
    s"""<div id="${Renderer.BannersId}" style="display:contents">${authored.offlineBanners}</div>"""
  )

  val chromeColors: Option[ChromeColors] = ChromeColors.from(authored)

  /** Follows the device's scheme outside the installed app; Chrome ignores it
    * inside one ([[PwaAssets]]).
    */
  val themeColors: List[(String, String)] =
    chromeColors.toList.flatMap { c =>
      List("light" -> c.light, "dark" -> c.dark)
        .map((scheme, color) => s"(prefers-color-scheme: $scheme)" -> color)
    }

  /** Marked `data-fh-head`: `fhHead` replaces them. */
  val themeColorTags: String =
    themeColors
      .map((media, color) =>
        s"""<meta name="theme-color" media="$media" content="$color" data-fh-head>"""
      )
      .mkString("\n  ")

  /** Beside the cards' in the page's set. `theme:` is no card name. */
  val setups: List[CardScript] =
    inlineScripts.zipWithIndex.map((body, i) => CardScript(s"theme:$i", body))
}

object CompiledTheme {

  /** `theme` with its CSS and JS through `css` and `script`, or what its own
    * rules refuse.
    */
  def of(
      theme: Theme,
      css: String => String,
      script: String => String
  ): Either[List[String], CompiledTheme] =
    theme.classes.errors match {
      case Nil =>
        Right(
          new CompiledTheme(
            theme,
            css(theme.styles),
            theme.inlineScripts.map(script)
          )
        )
      case errs => Left(errs)
    }

  /** Always the element, even empty: a later head patch needs a target. */
  def styleTag(id: String, parts: String*): String =
    parts.filter(_.nonEmpty).mkString(s"""<style id="$id">""", "", "</style>")
}
