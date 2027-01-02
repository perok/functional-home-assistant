package fh.view.runtime.decide

import api.homeassistant.TargetIds
import cats.syntax.all.*
import fh.view.model.{FetchTemplate, IdKind, Ready}
import scala.collection.immutable.ListMap

/** A declared call as the press found it. */
private[runtime] final case class Pressed(
    service: String,
    target: Option[TargetIds],
    exclude: TargetIds,
    data: ListMap[String, Any]
)

private[runtime] object Pressed {

  /** `call` run now, over `shared` with `posted` in hand. `Left` names a field
    * that gives no value.
    */
  def of(
      call: Ready.ServiceCall,
      shared: Shared,
      posted: Map[String, Any]
  ): Either[String, Pressed] =
    shared
      .answered(call.reads)
      .toRight("its fetches are not answered")
      .flatMap { answers =>
        val values = posted
        val in = new Evaluator.Lookup:
          def fetched(f: FetchTemplate): Object = answers.fetched(f)
          def variable(name: String): String | Null = answers.variable(name)
          override def posted(key: String): Any = values.getOrElse(key, null)
        def run(r: Evaluator.Run): Any = r(null, shared.states, in)
        def targetIds(m: ListMap[IdKind, List[Evaluator.Run]]) =
          def ids(k: IdKind) =
            m.getOrElse(k, Nil).flatMap(r => idsIn(run(r)))
          TargetIds(ids(IdKind.Entity), ids(IdKind.Area), ids(IdKind.Floor))
        def valued(field: String, r: Evaluator.Run): Either[String, Any] =
          Option(run(r)).toRight(s"$field gives no value")
        for
          service <- valued("service", call.service)
          data <- call.data.toList
            .traverse((k, r) => valued(s"data.$k", r).map(k -> _))
        yield Pressed(
          Steps.text(service),
          Option.unless(call.target.isEmpty)(targetIds(call.target)),
          targetIds(call.exclude),
          ListMap.from(data)
        )
      }

  /** A target entry's ids: one, a list of them, or none. */
  private def idsIn(v: Any): List[String] = v match
    case null            => Nil
    case xs: Iterable[?] => xs.toList.map(Steps.text).filter(_.nonEmpty)
    case x               => List(Steps.text(x)).filter(_.nonEmpty)
}
