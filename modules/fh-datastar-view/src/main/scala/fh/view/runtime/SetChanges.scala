package fh.view.runtime

/** What a set's owner logs when its shown list moves, and what a pull does with
  * it (plan step 6b): the members a page holding `was`'s list must place or
  * leave to show `now`'s. A member is its key; one is the same member only
  * while it is the same object, so a clause switch is a change. Every member
  * not logged keeps its place among the others, which is what lets a pull place
  * each logged one before its current successor, back to front.
  */
private[runtime] object SetChanges {

  /** What changed among the members a set shows, by key: those that came into
    * view, those that left it, and those in view on both sides that moved or
    * switched; `switched`, whether any did, so who is shown is not the same.
    */
  final case class Change(
      entered: List[String],
      left: List[String],
      moved: List[String],
      switched: Boolean
  ) {
    def isEmpty: Boolean = entered.isEmpty && left.isEmpty && moved.isEmpty
    def size: Int = entered.size + left.size + moved.size
    def keys: List[String] = entered ++ left ++ moved

    /** Who is shown is as it was, in whatever order. */
    def samePresence: Boolean = entered.isEmpty && left.isEmpty && !switched
  }

  val none: Change = Change(Nil, Nil, Nil, false)

  /** Worked out whole: each member that entered, left or switched, and each
    * kept one outside the longest run the two lists keep in order. Only what
    * lies between their common start and end is searched: those are in such a
    * run, and most changes are to one member of many.
    */
  def whole[A <: AnyRef](
      was: Vector[A],
      now: Vector[A],
      key: A => String
  ): Change = {
    val most = math.min(was.length, now.length)
    var from = 0
    while (from < most && (was(from) eq now(from))) from += 1
    var ends = 0
    while (
      ends < most - from &&
      (was(was.length - 1 - ends) eq now(now.length - 1 - ends))
    ) ends += 1
    val same = from + ends
    def rest(of: Vector[A]): List[String] =
      of.iterator.slice(from, of.length - ends).map(key).toList
    if (same == was.length && same == now.length) none
    else if (same == was.length) Change(rest(now), Nil, Nil, false)
    else if (same == now.length) Change(Nil, rest(was), Nil, false)
    else
      between(
        was.slice(from, was.length - ends),
        now.slice(from, now.length - ends),
        key
      )
  }

  private def between[A <: AnyRef](
      was: Vector[A],
      now: Vector[A],
      key: A => String
  ): Change = {
    val wasAt = was.indices.iterator.map(i => key(was(i)) -> i).toMap
    val nowKeys = now.iterator.map(key).toSet
    val (held, entered) = now.toList.partition(m => wasAt.contains(key(m)))
    val (kept, switched) = held.partition(m => was(wasAt(key(m))) eq m)
    val run = longestRun(kept.map(m => wasAt(key(m))).toArray)
    Change(
      entered.map(key),
      was.iterator.map(key).filterNot(nowKeys).toList,
      switched.map(key) ++
        kept.zipWithIndex.collect { case (m, i) if !run(i) => key(m) },
      switched.nonEmpty
    )
  }

  /** `list` less the members at `out` (ascending), with `in(j)` put after the
    * first `at(j)` of the rest (`at` never falling).
    */
  def merged[A](
      list: Vector[A],
      out: Array[Int],
      in: IndexedSeq[A],
      at: Array[Int]
  ): Vector[A] = {
    val b = Vector.newBuilder[A]
    var rest = 0
    var i = 0
    var o = 0
    var j = 0
    list.foreach { a =>
      if (o < out.length && out(o) == i) o += 1
      else {
        while (j < in.length && at(j) == rest) { b += in(j); j += 1 }
        b += a
        rest += 1
      }
      i += 1
    }
    while (j < in.length) { b += in(j); j += 1 }
    b.result()
  }

  /** Folded: `now` is `was` [[merged]] with `out`, `in` and `at`, so the rest
    * keep their order, and what changed among the first `shows` follows from
    * positions alone. A member taken out and put back is logged if it switched,
    * has another number of the rest before it, or passed another put back
    * beside it; one of the rest only by crossing the cut.
    */
  def folded[A <: AnyRef](
      was: Vector[A],
      now: Vector[A],
      out: Array[Int],
      in: IndexedSeq[A],
      at: Array[Int],
      shows: Int,
      key: A => String
  ): Change = {
    val outAt = new java.util.HashMap[String, Integer]()
    var o = 0
    var outShown = 0
    while (o < out.length) {
      outAt.put(key(was(out(o))), o)
      if (out(o) < shows) outShown += 1
      o += 1
    }
    var entered: List[String] = Nil
    var left: List[String] = Nil
    var moved: List[String] = Nil
    var switched = false
    var inShown = 0
    // The last of `out` left standing at this place.
    var place = -1
    var last = -1
    var j = 0
    while (j < in.length) {
      val k = key(in(j))
      val shown = at(j) + j < shows
      if (shown) inShown += 1
      if (at(j) != place) { place = at(j); last = -1 }
      outAt.remove(k) match
        case null       => if (shown) entered = k :: entered
        case i: Integer =>
          val p = i.intValue
          if (out(p) >= shows) { if (shown) entered = k :: entered }
          else if (!shown) left = k :: left
          else if (!(was(out(p)) eq in(j))) {
            switched = true
            moved = k :: moved
          } else if (out(p) - p != at(j) || p < last) moved = k :: moved
          else last = p
      j += 1
    }
    outAt.forEach((k, p) => if (out(p.intValue) < shows) left = k :: left)
    // How many of the rest are shown on each side: the cut moved over those
    // between.
    var crossed = (math.min(shows, was.length) - outShown) -
      (math.min(shows, now.length) - inShown)
    var i = math.min(shows, was.length) - 1
    o = outShown - 1
    while (crossed > 0) {
      if (o >= 0 && out(o) == i) o -= 1
      else {
        left = key(was(i)) :: left
        crossed -= 1
      }
      i -= 1
    }
    i = math.min(shows, now.length) - 1
    j = inShown - 1
    while (crossed < 0) {
      if (j >= 0 && at(j) + j == i) j -= 1
      else {
        entered = key(now(i)) :: entered
        crossed += 1
      }
      i -= 1
    }
    Change(entered, left, moved, switched)
  }

  /** What a page holding what `held` says does for the `logged` keys to show
    * `now`: each it holds leaves, then each in `now` is placed before the one
    * after it, or last, back to front, so each anchor is in place when its turn
    * comes.
    */
  def steps[A](
      now: Vector[A],
      logged: List[String],
      key: A => String,
      held: (String, Boolean) => Boolean
  ): (List[String], List[(A, Option[A])]) = {
    val keys = logged.toSet
    var shown = Set.empty[String]
    val places = List.newBuilder[(A, Option[A])]
    var i = now.length - 1
    while (i >= 0 && shown.size < keys.size) {
      val k = key(now(i))
      if (keys(k)) {
        shown += k
        places += now(i) -> now.lift(i + 1)
      }
      i -= 1
    }
    (keys.toList.filter(k => held(k, shown(k))), places.result())
  }

  /** The indices of a longest increasing run of `positions`, the members that
    * need no move. A set ordered on a live value reorders on every crossing,
    * and moving everything is a patch storm. O(n²) on purpose: n is a room's
    * lights, and this version is checkable.
    */
  def longestRun(positions: Array[Int]): Set[Int] = {
    val n = positions.length
    if (n == 0) Set.empty
    else {
      // len(i): longest increasing run ending at i. prev(i): its predecessor.
      val len = Array.fill(n)(1)
      val prev = Array.fill(n)(-1)
      // Loops, not a guarded `for`: its closure per step was over a third of
      // a reorder's plan (RenderBench.publishSetOrderedFanout).
      var i = 1
      while (i < n) {
        var j = 0
        while (j < i) {
          if (positions(j) < positions(i) && len(j) + 1 > len(i)) {
            len(i) = len(j) + 1
            prev(i) = j
          }
          j += 1
        }
        i += 1
      }
      Iterator
        .iterate((0 until n).maxBy(len))(prev(_))
        .takeWhile(_ >= 0)
        .toSet
    }
  }
}
