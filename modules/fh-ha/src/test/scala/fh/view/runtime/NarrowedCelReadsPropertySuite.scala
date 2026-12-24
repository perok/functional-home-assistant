package fh.view.runtime

import fh.view.runtime.decide.{Cel, Field}
import fh.view.runtime.homeassistant.EntityState
import hedgehog.*
import hedgehog.munit.HedgehogSuite
import io.circe.Json

/** What a narrowed CEL read answers cannot depend on anything outside the
  * fields it was narrowed to (plan: live sources, step 4), and a source that
  * uses `value` any other way comes back whole.
  *
  * A failing run names its seed; `HEDGEHOG_SEED=<seed>` replays it exactly.
  */
class NarrowedCelReadsPropertySuite extends HedgehogSuite {

  private val State = Field.State
  private def attr(n: String) = Field.Attr(n)

  private final case class Piece(src: String, fields: Option[Set[Field]])

  private val names = List("a", "b", "c", "d")

  private val genPiece: Gen[Piece] =
    for {
      n <- Gen.element1(names.head, names.tail*)
      piece <- Gen.element1[Piece](
        Piece("str(value.state)", Some(Set(State))),
        Piece(s"str(value.attr.$n)", Some(Set(attr(n)))),
        Piece(s"str(has(value.attr.$n))", Some(Set(attr(n)))),
        Piece(s"str(value.attr[?'$n'])", Some(Set(attr(n)))),
        Piece("value.entity_id", Some(Set.empty)),
        Piece("str(value.attr)", None),
        Piece(s"str('$n' in value.attr)", Some(Set(attr(n)))),
        Piece(
          s"str('$n' in value.attr ? value.attr['$n'] : '')",
          Some(Set(attr(n)))
        ),
        Piece("str(value.attr[value.state])", None),
        Piece("string(size(value.attr))", None),
        Piece("str(value.attr.a) + str(value)", None)
      )
    } yield piece

  private val genSource: Gen[(String, Option[Set[Field]])] =
    Gen.list(genPiece, Range.linear(1, 3)).map { ps =>
      val fields =
        if (ps.exists(_.fields.isEmpty)) None
        else Some(ps.flatMap(_.fields.get).toSet).filter(_.nonEmpty)
      ps.map(_.src).mkString(" + '|' + ") -> fields
    }

  private val genEntity: Gen[EntityState] =
    for {
      state <- Gen.element1("on", "off")
      attrs <- Gen.list(
        for {
          n <- Gen.element1(names.head, names.tail*)
          v <- Gen.int(Range.linear(0, 5))
        } yield n -> Json.fromInt(v),
        Range.linear(0, 4)
      )
    } yield EntityState("light.a", state, attrs.toMap)

  property("the analysis names exactly the fields of the narrowable forms") {
    for {
      generated <- genSource.forAll
    } yield Result.diff(Cel.valueFields(generated._1), generated._2)(_ == _)
  }

  property("a narrowed read is unchanged by any change outside its fields") {
    for {
      generated <- genSource.forAll
      e <- genEntity.forAll
      other <- genEntity.forAll
    } yield Cel.valueFields(generated._1) match {
      case None         => Result.success
      case Some(fields) =>
        val src = generated._1
        val program = Cel.parse(src).fold(m => sys.error(s"$src: $m"), identity)
        def run(x: EntityState) = Cel.run(program, x, "home")
        def keep(f: Field) = fields.contains(f)
        // Everything outside the fields taken from another entity.
        val changed = e.copy(
          state = if (keep(State)) e.state else other.state,
          attributes = names.flatMap { n =>
            (if (keep(attr(n))) e.attributes.get(n)
             else other.attributes.get(n)).map(n -> _)
          }.toMap
        )
        // And nothing outside them at all: the read took only its fields.
        val bare = e.copy(
          state = if (keep(State)) e.state else "x",
          attributes = e.attributes.filter((n, _) => keep(attr(n)))
        )
        Result.all(
          List(
            Result.diff(run(changed), run(e))(_ == _),
            Result.diff(run(bare), run(e))(_ == _)
          )
        )
    }
  }
}
