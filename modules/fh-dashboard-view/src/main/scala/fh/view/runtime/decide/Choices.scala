package fh.view.runtime.decide

import fh.view.runtime.homeassistant.EntityState
import fh.view.model.{Choice, Dashboard, FetchTemplate, Ready, VarValue}

/** Whether a viewer's value of a variable is one this dashboard takes (ADR
  * 0033), asked wherever one comes from: a press, a URL, or a page opened on
  * the build before.
  */
private[runtime] final class Choices(
    dashboard: Ready.Dashboard,
    decisions: Decisions
) {

  /** Where a session opening on `states` opens each variable with an initial
    * transform: its result, where every reader takes it. Otherwise the default
    * stands, as for a stale link.
    */
  private lazy val initialPrograms: List[(VarKey, String, Cel.Program)] =
    decisions.vars.initialTransforms.toList.map((key, t) =>
      (key, t.entityId, dashboard.initials(t.celKey))
    )

  def initialValuesFor(
      states: Map[String, EntityState]
  ): Map[VarKey, String] =
    adopt(
      Map.empty,
      Map.empty,
      initialPrograms.flatMap { (key, entityId, program) =>
        states
          .get(entityId)
          .map(Cel.run(program, _))
          .filter(VarValue.of(_).isDefined)
          .map(key -> _)
      }.toMap
    )._1

  /** One line per refused choice: every fetch reading the variable must find a
    * case for the value, and every panel it selects must have a member for it.
    * One that reads a variable of an island around this one as well refuses
    * nothing: what that holds is not this one's to say.
    */
  def refusals(choices: Map[VarKey, String]): List[String] = {
    val env = decisions.vars.env(choices)
    choices.toList.flatMap { (key, value) =>
      val why = (decisions.vars
        .readersOf(key)
        .flatMap(id =>
          decisions
            .fetchesForNode(id)
            .filterNot(a => decisions.vars.readsAround(id, a.fetch.variables))
            .flatMap(a => refusedAt(a.fetch, env.getOrElse(id, Map.empty)))
        ) ++
        decisions.vars.panelsSelectedBy(key).flatMap { gid =>
          Option.unless(decisions.picks.memberAt(gid, value).isDefined)(
            s"$gid takes ${Dashboard.membersText(decisions.picks.memberValues(gid))}"
          )
        }).distinct
      Option.when(why.nonEmpty)(
        s"'$value' is not a value '${key.name}' can take: ${why.mkString("; ")}"
      )
    }
  }

  /** A value no case takes, with no `otherwise`: decided over the viewer's
    * values alone, so a `by` that reads state is not refused for it.
    */
  private def refusedAt(
      f: FetchTemplate,
      vars: Map[String, String]
  ): Option[String] = f.input match
    case c @ Choice.Chosen(by, cases, _) if c.refusesUntaken =>
      val read = dashboard.answer(Map.empty, Evaluator.Lookup.of(vars))(by)
      Option.unless(c.takes(read))(
        s"'${Steps.text(read)}' is not one of " +
          cases.map(k => Steps.text(k.is.raw)).sorted.mkString(", ")
      )
    case _ => None

  /** `offered` on top of `kept`, each under [[refusals]] on its own, so one
    * stale value costs only its own variable. Checked over `starts`, as
    * [[PagePart.values]] lays them, and returned without them. In key order, so
    * which of two clashing values wins does not depend on a map's.
    */
  def adopt(
      starts: Map[VarKey, String],
      kept: Map[VarKey, String],
      offered: Map[VarKey, String]
  ): (Map[VarKey, String], List[String]) =
    offered.toList
      .sortBy((key, _) => (key.declarer, key.name))
      .foldLeft((kept, List.empty[String])) {
        case ((acc, refused), (key, value)) =>
          refusals(starts ++ acc + (key -> value)) match {
            case Nil  => (acc + (key -> value), refused)
            case more => (acc, refused ++ more)
          }
      }

  /** `s` with its values as this renderer takes them, checked once per
    * renderer: a dashboard edit can refuse a value the old one took (a removed
    * tab), and a refused or no longer declared value falls back to its
    * declaration, as a stale link does. The refusals, to log.
    */
  def recheck(s: PagePart): (PagePart, List[String]) =
    if (s.checkedBy.exists(_ eq decisions.generation)) (s, Nil)
    else
      def declared(m: Map[VarKey, String]) =
        m.filter((k, _) => decisions.vars.defaults.contains(k))
      val (initial, early) =
        adopt(Map.empty, Map.empty, declared(s.initialValues))
      val (chosen, late) = adopt(initial, Map.empty, declared(s.vars))
      (
        s.copy(
          initialValues = initial,
          vars = chosen,
          checkedBy = Some(decisions.generation)
        ),
        early ++ late
      )

  /** A line per choice of its own that shows nothing for `s`. */
  def anomalies(s: PagePart): List[String] =
    decisions.picks.selectionAnomalies(
      decisions.vars.env(s.values),
      gid =>
        decisions.vars
          .readsAround(gid, decisions.picks.varSelecting(gid).toList)
    )
}
