package fh.view.runtime

import scala.collection.immutable.TreeMap

/** Which shared source key last changed at which version, latest wins, and
  * nothing else: no value, no dashboard, no screen (plan principle 2). A key
  * moving leaves its old version's bucket, so the log is bounded by the keys
  * and [[since]] costs what changed. Part of [[StoreState]], written in the
  * same `Ref.modify` as the values, so a snapshot carries the log complete up
  * to its own version. It starts with the process.
  */
private[runtime] final case class SourceLog(
    at: Map[SourceKey, Long],
    byVersion: TreeMap[Long, List[SourceKey]]
) {

  /** `keys` changed at `version`, which is the newest here: a store's own
    * write, or the keys a widened watch owes at the version it found
    * ([[Watched]]).
    */
  def written(keys: Iterable[SourceKey], version: Long): SourceLog =
    if (keys.isEmpty) this
    else {
      val distinct = keys.toList.distinct
      val left = distinct.foldLeft(byVersion) { (buckets, k) =>
        at.get(k) match
          case None      => buckets
          case Some(old) =>
            buckets.get(old).fold(buckets) { b =>
              val rest = b.filterNot(_ == k)
              if (rest.isEmpty) buckets - old else buckets.updated(old, rest)
            }
      }
      SourceLog(
        distinct.foldLeft(at)(_.updated(_, version)),
        left.updated(version, left.getOrElse(version, Nil) ++ distinct)
      )
    }

  /** The keys that changed at `v` or later. */
  def since(v: Long): Iterator[SourceKey] =
    byVersion.iteratorFrom(v).flatMap(_._2)
}

private[runtime] object SourceLog {
  val empty: SourceLog = SourceLog(Map.empty, TreeMap.empty)
}
