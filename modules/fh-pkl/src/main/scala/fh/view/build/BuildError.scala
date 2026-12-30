package fh.view.build

import io.circe.Encoder

/** Why a site is not served, and where in its sources: what `/edit` writes
  * under the line. A place is read out of the message, since the page, the log
  * and `fh` all show that one text.
  */
final case class BuildError(message: String, places: List[BuildError.Place])
    derives Encoder.AsObject

object BuildError {

  /** `file` as `/edit` lists it. `line` is as the build read the file, and the
    * author may have typed since: `quote` tells which line it was.
    */
  final case class Place(
      file: String,
      line: Int,
      message: String,
      quote: Option[Quote]
  ) derives Encoder.AsObject

  /** Pkl quotes a line without its indentation; `from` and `length` are of what
    * its carets mark there.
    */
  final case class Quote(text: String, from: Int, length: Int)
      derives Encoder.AsObject

  def of(message: String, workspace: os.Path): BuildError =
    BuildError(message, inPkl(message, workspace).toList ++ inChecks(message))

  /** One place for the whole message: the innermost frame in the workspace, the
    * rest being who asked for it.
    */
  private def inPkl(message: String, workspace: os.Path): Option[Place] = {
    val parts = message.split("\n\n").toList
    parts.collectFirst(Function.unlift {
      case Frame(line, text, pad, carets, uri) =>
        fileIn(uri, workspace).map(
          Place(
            _,
            line.toInt,
            parts
              .filterNot(Frame.matches)
              .mkString("\n\n")
              .stripPrefix("–– Pkl Error ––\n")
              .strip,
            // The carets stand under the text, which `4 | ` is before.
            Some(Quote(text, pad.length - line.length - 3, carets.length))
          )
        )
      case _ => None
    })
  }

  private val Frame =
    """(\d+) \| (.*)\n( *)(\^+)\nat [^\n]*\((file:[^\n]*)\)\s*""".r

  private def fileIn(uri: String, workspace: os.Path): Option[String] =
    Option(os.Path(java.nio.file.Path.of(java.net.URI.create(uri))))
      .filter(_.startsWith(workspace))
      .map(_.relativeTo(workspace).toString)

  /** Ours, one to a line: `… (at site.pkl:12): …`. */
  private def inChecks(message: String): List[Place] =
    message.linesIterator.flatMap { line =>
      Located
        .findFirstMatchIn(line)
        .map(at =>
          Place(
            at.group(1),
            at.group(2).toInt,
            line.replace(at.matched, ""),
            None
          )
        )
    }.toList

  private val Located = """ \(at ([^\s:]+):(\d+)\)""".r
}
