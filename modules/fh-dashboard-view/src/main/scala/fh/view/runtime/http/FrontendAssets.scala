package fh.view.runtime.http

import io.circe.parser.parse

import java.nio.charset.StandardCharsets.UTF_8

/** The vite bundle, addressed by entry name: filenames carry a content hash,
  * which is what makes serving them `immutable` honest. Read once at
  * class-init; anything missing fails startup rather than serving a page that
  * silently does nothing.
  */
object FrontendAssets {

  private val ManifestPath = "/web/manifest.json"

  /** Every file built, with the entry's name where it has one: a grammar the
    * editor fetches has none.
    */
  private val built: List[(Option[String], String)] = {
    val json = resourceText(ManifestPath)
    val parsed = parse(json).getOrElse(
      sys.error(s"$ManifestPath is not valid JSON")
    )
    for {
      obj <- parsed.asObject.toList
      (_, entry) <- obj.toList
      cursor = entry.hcursor
      file <- cursor.get[String]("file").toOption
    } yield cursor.get[String]("name").toOption -> file
  }

  /** Keyed by entry name, not vite's key, which is the source path and would
    * put the source tree's layout into Scala.
    */
  private val entries: Map[String, String] =
    built.collect { case (Some(name), file) => name -> file }.toMap
  if (entries.isEmpty) sys.error(s"$ManifestPath names no entries")

  // Relative, so it resolves against `<base href>`.
  def url(entry: String): String = entries.getOrElse(
    entry,
    sys.error(
      s"no frontend entry '$entry' in $ManifestPath (have: ${entries.keys.toList.sorted.mkString(", ")})"
    )
  )

  /** What a card's address names (`cardDef.jsModules`), which has no hash:
    * `classpath:/web/<entry>.js`.
    */
  def at(address: String): Option[String] = address match {
    case s"classpath:/web/$entry.js" => entries.get(entry)
    case _                           => None
  }

  def content(entry: String): String = resourceText("/" + url(entry))

  /** The route's guard: only names this build produced, so there is no path to
    * sanitise.
    */
  def serves(file: String): Boolean = built.exists(_._2 == s"web/$file")

  private def resourceText(path: String): String =
    Option(getClass.getResourceAsStream(path))
      .map { in =>
        try new String(in.readAllBytes(), UTF_8)
        finally in.close()
      }
      .getOrElse(
        sys.error(
          s"missing bundled frontend resource $path — run `sbt fh-dashboard-view/frontendBundle` (needs node + npm)"
        )
      )
}
