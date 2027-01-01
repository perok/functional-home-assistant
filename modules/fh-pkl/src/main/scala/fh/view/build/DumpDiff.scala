package fh.view.build

/** What moved between two rendered dumps, for a log line: `sensor.phone icon`,
  * or `sensor.phone` for an entity that came or went. An area, floor or device
  * is named as the dump has it.
  */
private[view] object DumpDiff {

  // `class E_light_kitchen extends …` and `const hidden e_light_kitchen: …`
  // are two blocks of one entity.
  private val Header = """(?:class|const hidden) [^_\s]+_(\w+).*\{""".r
  private val EntityId = """  entity_id = "(.+)"""".r
  private val Property = """  (?:hidden )?(\w+).*""".r

  def moved(before: String, after: String): List[String] = {
    val (was, is) = (blocks(before), blocks(after))
    (was.keySet ++ is.keySet).toList.sorted.flatMap { key =>
      val name = List(is, was)
        .flatMap(_.get(key))
        .flatten
        .collectFirst { case (_, EntityId(id)) => id }
        .getOrElse(key)
      (was.get(key), is.get(key)) match {
        case (Some(old), Some(now)) =>
          old
            .diff(now)
            .union(now.diff(old))
            .map(_._1)
            .toList
            .sorted
            .map(property => s"$name $property")
        case _ => List(name)
      }
    }
  }

  private def blocks(dump: String): Map[String, Set[(String, String)]] =
    dump.linesIterator
      .foldLeft(
        (Map.empty[String, Set[(String, String)]], Option.empty[String])
      ) { case ((seen, current), line) =>
        (line, current) match {
          case (Header(name), _) =>
            (seen.updated(name, seen.getOrElse(name, Set.empty)), Some(name))
          case ("}", _)                         => (seen, None)
          case (Property(property), Some(name)) =>
            (seen.updated(name, seen(name) + (property -> line)), current)
          case _ => (seen, current)
        }
      }
      ._1
}
