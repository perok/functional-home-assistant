package fh.view.runtime.render

/** Text put into markup, or into a script's string. */
private[runtime] object Escape {

  // Backslash first, or its own escapes are escaped.
  def jsString(s: String): String =
    s.replace("\\", "\\\\").replace("'", "\\'")

  // Ampersand first, or the entities are double-escaped.
  def html(s: String): String =
    s.replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&#39;")
}
