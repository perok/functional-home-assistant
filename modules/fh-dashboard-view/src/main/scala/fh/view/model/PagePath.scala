package fh.view.model

/** The path of a page, below `/d/`: the key of each island it goes through,
  * from the outside in. None is the site's default page.
  */
final case class PagePath(keys: List[String]) derives CanEqual:

  /** As the URL has it, relative to the app's base: `d/upstairs/bedroom`, and
    * `` for the default page.
    */
  def url: String = if (keys.isEmpty) "" else s"d/$text"

  /** As an expression reads it ([[PagePath.Name]]) and a tap spells it. */
  val text: String = keys.mkString("/")

object PagePath:

  val default: PagePath = PagePath(Nil)

  def of(url: String): Option[PagePath] =
    if (url.isEmpty) Some(default)
    else
      Option
        .when(url.startsWith("d/"))(PagePath(url.drop(2).split("/", -1).toList))
        .filterNot(_.keys.contains(""))

  /** What an expression reads the page's path as, on any island of it, with the
    * defaults it ends in filled in ([[SitePaths.at]]). A variable only the
    * session sets, the same one on every island.
    */
  val Name: String = "page_path"
