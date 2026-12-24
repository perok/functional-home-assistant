package fh.view.runtime.decide

import fh.view.model.{NodeId, SignalId}
import io.circe.Json

/** A node variable's identity: the node declaring it and its name (ADR 0033). A
  * viewer's choice is keyed by it, and every spelling of the variable on the
  * page comes from it, which `VarSignalNamesSuite` checks on a real page.
  */
final case class VarKey(declarer: NodeId, name: String) derives CanEqual:

  /** The selection group, which also names the pending ask (ADR 0025). */
  def group: String = s"var_${declarer}__$name"

  /** `_`-prefixed, so only the SSE GET carries it (`PageWire.SseInclude`). */
  def committedSignal: SignalId = SignalId.derived(s"_$group")

  def pendingSignal: SignalId = SignalId.derived(s"${committedSignal}__pending")

  /** Where this session opened it, which the URL mirror leaves off the URL as
    * it does the declared value: an initial value is not a choice, so a refresh
    * decides it afresh.
    */
  def initialValueSignal: SignalId =
    SignalId.derived(s"${committedSignal}__initialValue")

  /** The URL mirror, which survives a refresh: `v.<declarer>.<name>`, or
    * `v.<name>` on the page root, unambiguous since a node id has no `.`.
    */
  def urlParam: String =
    if declarer == NodeId.PageRoot then s"${VarKey.ParamPrefix}$name"
    else s"${VarKey.ParamPrefix}$declarer.$name"

  /** Empties the ask once the commit agrees. Comparing to the commit, rather
    * than clearing in the frame, keeps tap A's response from clearing tap B's
    * ask.
    */
  def pendingClear: String =
    s"$$$pendingSignal !== '' && $$$committedSignal == $$$pendingSignal && ($$$pendingSignal = '')"

object VarKey:

  val ParamPrefix: String = "v."
  val SignalPrefix: String = "_var_"

  /** [[VarKey.urlParam]]'s spellings. Untrusted: the caller narrows it to
    * declarations.
    */
  def fromParam(key: String): Option[VarKey] =
    Option
      .when(key.startsWith(ParamPrefix))(key.drop(ParamPrefix.length))
      .flatMap {
        _.split('.').toList match {
          case node :: name :: Nil if node.nonEmpty && name.nonEmpty =>
            Some(VarKey(NodeId.derived(node), name))
          case name :: Nil if name.nonEmpty =>
            Some(VarKey(NodeId.PageRoot, name))
          case _ => None
        }
      }

  /** A signals frame, never carrying a null (`Datastar.signalsJson`). */
  def committedSignals(values: Map[VarKey, String]): Map[SignalId, Json] =
    values.map((key, value) => key.committedSignal -> Json.fromString(value))
