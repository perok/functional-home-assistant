package fh.view.build

/** Which directory holds pkl's packages, for a workspace. */
object PklCache {

  /** `base.pkl`'s three steps in the same order, without loading the project,
    * which is unloadable before the first dump.
    */
  def of(dashboardsDir: os.Path): os.Path =
    sys.env
      .get("FH_PKL_CACHE_DIR")
      .orElse(fromMachineFile(dashboardsDir))
      .map(os.Path(_))
      .getOrElse(os.Path(default))

  private def fromMachineFile(dashboardsDir: os.Path): Option[String] = {
    val file = dashboardsDir / ".fh" / "machine.json"
    Option
      .when(os.exists(file))(os.read(file))
      .flatMap(io.circe.parser.parse(_).toOption)
      .flatMap(_.hcursor.get[String]("cacheDir").toOption)
  }

  /** pkl's own default (`$XDG_CACHE_HOME/pkl`, else `~/.cache/pkl`), shared
    * with the CLI and pkl-lsp. The add-on overrides it: in the container it is
    * an image layer, wiped per update.
    */
  def default: String =
    // pkl internals, not its API; the build.sbt pin keeps this honest.
    Option(org.pkl.core.util.IoUtils.getSystemModuleCacheDir())
      .getOrElse(
        sys.error(
          "pkl has no default package cache dir (no XDG_CACHE_HOME, no user.home); set FH_PKL_CACHE_DIR"
        )
      )
      .toString
}
