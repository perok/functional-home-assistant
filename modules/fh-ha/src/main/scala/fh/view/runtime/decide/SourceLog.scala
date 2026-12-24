package fh.view.runtime.decide

import scala.collection.immutable.TreeMap

/** Which source key last changed at which number, latest wins, and nothing
  * else: no value, no dashboard, no screen. A key moving leaves its old
  * number's bucket, so the log is bounded by the keys and [[since]] costs what
  * changed.
  *
  * Shared sources are logged in [[StoreState]], written in the same
  * `Ref.modify` as the values, so a snapshot carries the log complete up to its
  * own version; a session's own in its [[SessionState]], at its own counter.
  * Each is read after its own number ([[Reached]]).
  */
private[runtime] final case class SourceLog(
    at: Map[SourceKey, Long],
    byVersion: TreeMap[Long, List[SourceKey]]
) {

  /** `keys` changed at `version`, no older than any here: a second write at the
    * newest number joins the first.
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
        // One concat, not an update a key: it copies each node it touches
        // once (a frame of twenty keys: ~8 KB a key at a time).
        at ++ distinct.iterator.map(_ -> version),
        left.updated(
          version,
          // Asked only of a second write: a lookup on every frame's write
          // cost the store ~650 B a frame.
          if (version > latest) distinct
          else
            left.get(version).fold(distinct)(had => (had ++ distinct).distinct)
        )
      )
    }

  /** The number the newest key here changed at; 0 for none. */
  def latest: Long = if (byVersion.isEmpty) 0L else byVersion.lastKey

  /** The keys that changed at `v` or later. Asked for the newest number alone,
    * the common read (a pull one frame on, once per dropped decision:
    * `RenderBench.viewerPull`), it hands back the list held there, uncopied.
    */
  def since(v: Long): List[SourceKey] = {
    val last = latest
    if (v > last) Nil
    else if (v == last) byVersion.getOrElse(v, Nil)
    else {
      val keys = List.newBuilder[SourceKey]
      byVersion.valuesIteratorFrom(v).foreach(keys ++= _)
      keys.result()
    }
  }
}

private[runtime] object SourceLog {
  val empty: SourceLog = SourceLog(Map.empty, TreeMap.empty)
}
