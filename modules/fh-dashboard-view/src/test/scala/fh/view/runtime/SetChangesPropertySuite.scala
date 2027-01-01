package fh.view.runtime

import fh.view.runtime.decide.{GroupMembers, Presence, Seen, SetChanges}
import hedgehog.*
import hedgehog.core.SuccessCount
import hedgehog.munit.HedgehogSuite

// This suite's own `assertEquals` returns a Result a plain `test` ignores.
import _root_.munit.Assertions.assertEquals as same

/** [[SetChanges]]: what a set's owner logs, run through a pull's steps on the
  * page it reached, leaves the page showing the set now, and moves no more than
  * it must.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class SetChangesPropertySuite extends HedgehogSuite {

  /** A member in one clause: another clause of the same key is another object,
    * as a switch is.
    */
  private final class M(val k: Int, val clause: Int) derives CanEqual {
    override def toString: String =
      ('a' + k).toChar.toString + (if (clause == 0) "" else "'")
  }

  private val pool: Vector[Vector[M]] = Vector.tabulate(10, 2)(M(_, _))

  private val key: M => String = _.k.toString

  private def ms(letters: String): Vector[M] =
    letters.toVector.filter(_ != ' ').map(c => pool(c - 'a')(0))

  /** The change a fold over every candidate logs ([[MemberGraph]]'s
    * `foldedWhole`): every member taken out and put back in `now`'s order.
    */
  private def whole(was: Vector[M], now: Vector[M]): SetChanges.Change =
    SetChanges.folded(
      was,
      now,
      was.indices.toArray,
      now,
      new Array[Int](now.length),
      Int.MaxValue,
      key
    )

  private def show(leaves: List[String], places: List[(M, Option[M])]) =
    leaves.map(k => s"Leave(${pool(k.toInt)(0)})") ++
      places.map((m, b) => s"Place($m, ${b.fold("end")(_.toString)})")

  /** The steps a page holding `was` takes for the owner's whole diff. */
  private def plan(was: String, now: String): List[String] = {
    val (w, n) = (ms(was), ms(now))
    val (leaves, places) = SetChanges.steps(
      n,
      whole(w, n).keys,
      key,
      (k, _) => w.exists(key(_) == k)
    )
    show(leaves, places)
  }

  test("a page that already shows the set plans nothing") {
    same(plan("a b c", "a b c"), Nil)
    same(plan("", ""), Nil)
  }

  test("a reorder moves the fewest members, leaving first") {
    same(plan("a b c", "c a b"), List("Leave(c)", "Place(c, a)"))
  }

  test("a reorder moves the FEWEST members that can produce it") {
    // A set ordered on a live value reorders whenever two members cross, so
    // moving everything on each crossing would be a patch storm.
    same(plan("a b c d", "a d b c"), List("Leave(d)", "Place(d, b)"))
    // A full reversal costs n-1; which element stays is arbitrary.
    same(plan("a b c", "c b a").count(_.startsWith("Leave")), 2)
  }

  test("members gone leave one by one") {
    same(plan("a b", ""), List("Leave(a)", "Leave(b)"))
  }

  test("a member arriving between two held ones is placed before the later") {
    same(plan("a b", "a c b"), List("Place(c, b)"))
    same(plan("a b", "a b c"), List("Place(c, end)"))
  }

  /** The page a client is left with, or the first step it could not take. A
    * leave of what is not there only warns, so `unsure` allows it.
    */
  private def run(
      start: Vector[M],
      leaves: List[String],
      places: List[(M, Option[M])],
      unsure: Boolean = false
  ): Either[String, Vector[M]] = {
    val left = leaves.foldLeft[Either[String, Vector[M]]](Right(start)) {
      (acc, k) =>
        acc.flatMap(page =>
          if (page.exists(key(_) == k)) Right(page.filterNot(key(_) == k))
          else if (unsure) Right(page)
          else Left(s"Leave($k) of a member not on $page")
        )
    }
    places.foldLeft(left) { case (acc, (m, before)) =>
      acc.flatMap(page =>
        if (page.exists(key(_) == key(m)))
          Left(s"Place($m) of a member already on $page")
        else
          before match
            case None    => Right(page :+ m)
            case Some(b) =>
              val i = page.indexWhere(key(_) == key(b))
              if (i < 0) Left(s"Place($m) before $b, not on $page")
              else Right(page.patch(i, List(m), 0))
      )
    }
  }

  private def shuffled[A](xs: List[A]): Gen[List[A]] =
    Gen
      .int(Range.constant(0, 1000))
      .list(Range.singleton(xs.size))
      .map(ks => xs.zip(ks).sortBy(_._2).map(_._1))

  /** Some of keys 0 until m, in any order, each in either clause. */
  private def members(m: Int): Gen[Vector[M]] =
    for {
      picks <- Gen
        .frequency1(3 -> Gen.constant(true), 1 -> Gen.constant(false))
        .list(Range.singleton(m))
      clauses <- Gen
        .frequency1(4 -> Gen.constant(0), 1 -> Gen.constant(1))
        .list(Range.singleton(m))
      out <- shuffled(
        List.range(0, m).zip(picks).zip(clauses).collect {
          case ((k, true), c) => pool(k)(c)
        }
      )
    } yield out.toVector

  private final case class Whole(was: Vector[M], now: Vector[M]) {
    val logged: List[String] = whole(was, now).keys
    val (leaves, places) =
      SetChanges.steps(now, logged, key, (k, _) => was.exists(key(_) == k))
    // Kept in the same clause: the members a diff may leave standing.
    val kept: Vector[M] = now.filter(m => was.exists(_ eq m))
  }

  private val genWhole: Gen[Whole] = for {
    m <- Gen.int(Range.linear(1, 9))
    was <- members(m)
    now <- Gen.frequency1[Vector[M]](
      4 -> members(m),
      1 -> Gen.constant(was),
      1 -> shuffled(was.toList).map(_.toVector)
    )
  } yield Whole(was, now)

  // Brute force over subsets, so it shares nothing with the diff's search.
  private def longestIncreasing(xs: List[Int]): Int =
    (0 until (1 << xs.size)).iterator
      .map(mask =>
        xs.zipWithIndex.collect { case (x, i) if (mask >> i & 1) == 1 => x }
      )
      .filter(sub => sub.zip(sub.drop(1)).forall((a, b) => a < b))
      .map(_.size)
      .max

  private def check[A](gen: Gen[A], label: String)(f: A => Result): Unit =
    property(label, _.copy(testLimit = SuccessCount(300))) {
      gen.forAll.map(f)
    }

  check(genWhole, "a whole diff, run on the page, shows the set now") { c =>
    run(c.was, c.leaves, c.places) ==== Right(c.now)
  }

  check(
    genWhole,
    "a whole diff moves the kept members less a longest increasing run"
  ) { c =>
    val moved = c.kept.count(m => c.logged.contains(key(m)))
    moved ==== c.kept.size -
      longestIncreasing(c.kept.toList.map(m => c.was.indexWhere(_ eq m)))
  }

  /** A set ordered by rank, ties by key, shown to `shows`: `touched` members
    * moved, came, went or switched; the rest kept their rank.
    */
  private final case class Folded(
      was: Vector[M],
      now: Vector[M],
      touched: Set[String],
      shows: Int
  ) {
    // As the owner folds it ([[MemberGraph]]): the touched taken out, and each
    // put back after as many of the rest as `now` has before it.
    private val out =
      was.indices.filter(i => touched(key(was(i)))).toArray
    private val in = now.filter(m => touched(key(m)))
    private val at = in
      .map(m => now.takeWhile(_ ne m).count(o => !touched(key(o))))
      .toArray
    val all: Vector[M] = SetChanges.merged(was, out, in, at)
    val change: SetChanges.Change =
      SetChanges.folded(was, now, out, in, at, shows, key)
    val logged: List[String] = change.keys
    val page: Vector[M] = was.take(shows)
    val (leaves, places) = SetChanges.steps(
      now.take(shows),
      logged,
      key,
      (k, _) => page.exists(key(_) == k)
    )
  }

  private val genFolded: Gen[Folded] = for {
    m <- Gen.int(Range.linear(1, 9))
    // Few ranks, so ties are common.
    rank = Gen.int(Range.constant(0, 4)).list(Range.singleton(m))
    flag = Gen.boolean.list(Range.singleton(m))
    clause = Gen
      .frequency1(4 -> Gen.constant(0), 1 -> Gen.constant(1))
      .list(Range.singleton(m))
    ranks <- rank
    present <- flag
    clauses <- clause
    touched <- flag
    newRanks <- rank
    newPresent <- flag
    newClauses <- clause
    shows <- Gen.int(Range.linear(1, 10))
  } yield {
    def ordered(r: List[Int], p: List[Boolean], c: List[Int]) =
      List
        .range(0, m)
        .filter(p)
        .sortBy(k => (r(k), k))
        .map(k => pool(k)(c(k)))
        .toVector
    def moved[A](was: List[A], now: List[A]) =
      List.range(0, m).map(k => if (touched(k)) now(k) else was(k))
    Folded(
      ordered(ranks, present, clauses),
      ordered(
        moved(ranks, newRanks),
        moved(present, newPresent),
        moved(clauses, newClauses)
      ),
      List.range(0, m).filter(touched).map(_.toString).toSet,
      shows
    )
  }

  check(genFolded, "a folded diff, run on the page, shows the set now") { c =>
    run(c.page, c.leaves, c.places) ==== Right(c.now.take(c.shows))
  }

  check(genFolded, "a folded list is the set now, and its change says who") {
    c =>
      val was = c.page.toSet
      val now = c.now.take(c.shows).toSet
      Result.all(
        List(
          c.all ==== c.now,
          c.change.entered.toSet ==== (now.map(key) -- was.map(key)),
          c.change.left.toSet ==== (was.map(key) -- now.map(key)),
          c.change.samePresence ==== (was == now)
        )
      )
  }

  // Rare enough in the cases above that a run of them can miss it.
  test("two touched members swapping between the same neighbours are logged") {
    val List(a, b, c) = List.range(0, 3).map(pool(_)(0)): @unchecked
    val f = Folded(Vector(a, b, c), Vector(b, a, c), Set(a, b).map(key), 3)
    same(run(f.page, f.leaves, f.places), Right(f.now))
  }

  test("members put back at one place move only outside their longest run") {
    val List(a, b, c, d, e) = List.range(0, 5).map(pool(_)(0)): @unchecked
    val f = Folded(
      Vector(a, b, c, d, e),
      Vector(a, e, b, c, d),
      Set(b, c, d, e).map(key),
      5
    )
    same(f.logged, List(key(e)))
    same(run(f.page, f.leaves, f.places), Right(f.now))
  }

  check(
    genFolded,
    "a folded diff logs no untouched member that stayed in view"
  ) { c =>
    val stayed = (c.page.map(key).toSet & c.now.take(c.shows).map(key).toSet)
    (c.logged.toSet & (stayed -- c.touched)) ==== Set.empty
  }

  /** One member's view over versions 0 to `flips.size`, changing at each
    * version whose flip is set; `n`, a page's number.
    */
  private final case class History(
      start: Boolean,
      flips: List[Boolean],
      n: Int
  ) {
    val shown: Vector[Boolean] =
      flips.scanLeft(start)((s, f) => s != f).toVector

    val seen: Option[Seen] =
      flips.zipWithIndex.foldLeft(Option.empty[Seen]) {
        case (s, (true, i)) =>
          val at = (i + 1).toLong
          Some(if (shown(i + 1)) Seen.entering(s, at) else Seen.leaving(s, at))
        case (s, _) => s
      }

    def held: Boolean =
      GroupMembers(
        Vector.empty,
        Presence(Vector.empty),
        Vector.empty,
        null,
        seen.fold(Map.empty)(s => Map("e" -> s))
      ).heldAt("e", n.toLong, shown.last)
  }

  private val genHistory: Gen[History] = for {
    k <- Gen.int(Range.linear(0, 7))
    start <- Gen.boolean
    flips <- Gen
      .frequency1(1 -> Gen.constant(true), 2 -> Gen.constant(false))
      .list(Range.singleton(k))
    n <- Gen.int(Range.linear(0, k))
  } yield History(start, flips, n)

  check(genHistory, "a member a page held is said to be held") { h =>
    if (h.shown(h.n)) Result.assert(h.held) else Result.success
  }

  check(genHistory, "a member that changed at most twice is told exactly") {
    h =>
      if (h.flips.count(identity) > 2) Result.success
      else h.held ==== h.shown(h.n)
  }

  /** The set at versions 0 to k, each worked out whole from the one before, and
    * a page at `n`: what a pull reads is every key logged after it.
    */
  private final case class Pull(lists: Vector[Vector[M]], n: Int) {
    val seen: Map[String, Seen] =
      (1 until lists.size).foldLeft(Map.empty[String, Seen]) { (s, v) =>
        val was = lists(v - 1).map(key).toSet
        val now = lists(v).map(key).toSet
        val entered = (now -- was).foldLeft(s)((acc, k) =>
          acc.updated(k, Seen.entering(acc.get(k), v.toLong))
        )
        (was -- now).foldLeft(entered)((acc, k) =>
          acc.updated(k, Seen.leaving(acc.get(k), v.toLong))
        )
      }
    val logged: List[String] = (n + 1 until lists.size)
      .flatMap(v => whole(lists(v - 1), lists(v)).keys)
      .toList
    val group = GroupMembers(
      Vector.empty,
      Presence(Vector.empty),
      Vector.empty,
      null,
      seen
    )
    val (leaves, places) = SetChanges.steps(
      lists.last,
      logged,
      key,
      group.heldAt(_, n.toLong, _)
    )
  }

  private val genPull: Gen[Pull] = for {
    m <- Gen.int(Range.linear(1, 7))
    k <- Gen.int(Range.linear(1, 5))
    lists <- members(m).list(Range.singleton(k + 1))
    n <- Gen.int(Range.linear(0, k - 1))
  } yield Pull(lists.toVector, n)

  check(
    genPull,
    "every key logged since a page's number, run on it, shows the set now"
  ) { p =>
    run(p.lists(p.n), p.leaves, p.places, unsure = true) ==== Right(
      p.lists.last
    )
  }
}
