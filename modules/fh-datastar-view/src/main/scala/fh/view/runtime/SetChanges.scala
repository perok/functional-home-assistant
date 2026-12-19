package fh.view.runtime

/** What a set's owner logs when its shown list moves, and what a pull does with
  * it: the members a page holding `was`'s list must place or leave to show
  * `now`'s. A member is its key; one is the same member only while it is the
  * same object, so a clause switch is a change. Every member not logged keeps
  * its place among the others, which is what lets a pull place each logged one
  * before its current successor, back to front.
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

  /** How a list kept in order sorts, each item beside its order key: a set's
    * members, an ordered aggregate's candidates. Ties are the owner's to break,
    * as a full sort would.
    */
  trait Precedes[A]:
    def before(
        a: A,
        aKey: Array[Any] | Null,
        b: A,
        bKey: Array[Any] | Null
    ): Boolean

  /** Where `m`, keyed `key`, goes among `all` (keyed `keys`) less those at
    * `out` (ascending): after as many of the rest as it does not sort before,
    * as a full sort would put it. The rest are read in place, not copied: a
    * fold costs what it touched.
    */
  def insertAt[A](
      all: Vector[A],
      keys: Vector[Array[Any]] | Null,
      out: Array[Int],
      m: A,
      key: Array[Any] | Null,
      by: Precedes[A]
  ): Int = {
    // The rest's `r`th, by its index in `all`: `r` plus the taken-out before
    // it, those whose `out(o) - o` (the rest before them) is at most `r`.
    // Searched, not walked: a bulk fold probes once per member it puts back.
    def at(r: Int): Int = {
      var lo = 0
      var hi = out.length
      while (lo < hi) {
        val mid = (lo + hi) >>> 1
        if (out(mid) - mid <= r) lo = mid + 1 else hi = mid
      }
      r + lo
    }
    def after(r: Int): Boolean = {
      val i = at(r)
      by.before(all(i), if (keys == null) null else keys.nn(i), m, key)
    }
    var lo = 0
    var hi = all.length - out.length
    while (lo < hi) {
      val mid = (lo + hi) >>> 1
      if (after(mid)) lo = mid + 1 else hi = mid
    }
    lo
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
    * has another number of the rest before it, or is outside the longest run of
    * those put back at its place in their old order; one of the rest only by
    * crossing the cut.
    *
    * `was` a b c d, `out` [1], `in` [b], `at` [2]: `now` is a c b d, and b is
    * logged as moved, one of the rest before it then (`out(p) - p`), two now.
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
    // Put back among the same rest as before, by `in`'s index and `out`'s.
    val stay = if (in.length > 1) new Array[Int](in.length) else null
    val stayWas = if (stay == null) null else new Array[Int](in.length)
    var stays = 0
    var j = 0
    while (j < in.length) {
      val k = key(in(j))
      val shown = at(j) + j < shows
      if (shown) inShown += 1
      outAt.remove(k) match
        case null       => if (shown) entered = k :: entered
        case i: Integer =>
          val p = i.intValue
          if (out(p) >= shows) { if (shown) entered = k :: entered }
          else if (!shown) left = k :: left
          else if (!(was(out(p)) eq in(j))) {
            switched = true
            moved = k :: moved
          } else if (out(p) - p != at(j)) moved = k :: moved
          else if (stay != null) {
            stay(stays) = j
            stayWas.nn(stays) = p
            stays += 1
          }
      j += 1
    }
    var g = 0
    while (g < stays) {
      var e = g + 1
      while (e < stays && at(stay.nn(e)) == at(stay.nn(g))) e += 1
      if (e - g > 1) {
        val run = longestRun(java.util.Arrays.copyOfRange(stayWas.nn, g, e))
        var r = 0
        while (r < run.length) {
          if (!run(r)) moved = key(in(stay.nn(g + r))) :: moved
          r += 1
        }
      }
      g = e
    }
    o = out.length - 1
    while (o >= 0) {
      if (out(o) < shows) {
        val k = key(was(out(o)))
        if (outAt.containsKey(k)) left = k :: left
      }
      o -= 1
    }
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

  /** Which of `positions` are in a longest increasing run: the members that
    * need no move. A set ordered on a live value reorders on every crossing,
    * and moving everything is a patch storm.
    */
  def longestRun(positions: Array[Int]): Array[Boolean] = {
    val n = positions.length
    val run = new Array[Boolean](n)
    // tails(l): the index ending the run of length l + 1 whose last is least.
    val tails = new Array[Int](n)
    val prev = new Array[Int](n)
    var len = 0
    var i = 0
    while (i < n) {
      var lo = 0
      var hi = len
      while (lo < hi) {
        val mid = (lo + hi) >>> 1
        if (positions(tails(mid)) < positions(i)) lo = mid + 1 else hi = mid
      }
      prev(i) = if (lo > 0) tails(lo - 1) else -1
      tails(lo) = i
      if (lo == len) len += 1
      i += 1
    }
    var k = if (len > 0) tails(len - 1) else -1
    while (k >= 0) { run(k) = true; k = prev(k) }
    run
  }
}
