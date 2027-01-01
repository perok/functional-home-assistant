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

  /** Emptied by the page once the commit agrees (`datastar.ts`). */
  def pendingSignal: SignalId = SignalId.derived(s"${committedSignal}__pending")

  /** Where this session opened it, which the URL mirror leaves off the URL as
    * it does the declared value: an initial value is not a choice, so a refresh
    * decides it afresh.
    */
  def initialValueSignal: SignalId =
    SignalId.derived(s"${committedSignal}__initialValue")

  /** The URL mirror, which survives a refresh: unambiguous, since a node id has
    * no `.`.
    */
  def urlParam: String = s"${VarKey.ParamPrefix}$declarer.$name"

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
          case _ => None
        }
      }

  /** A signals frame, never carrying a null (`Datastar.signalsJson`). */
  def committedSignals(values: Map[VarKey, String]): Map[SignalId, Json] =
    values.map((key, value) => key.committedSignal -> Json.fromString(value))
