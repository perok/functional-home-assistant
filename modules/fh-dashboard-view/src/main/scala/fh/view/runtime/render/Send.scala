package fh.view.runtime.render

import cats.Monoid
import fh.view.model.SignalId
import io.circe.Json

/** What one step sends, whatever caused it: every value it moved, the HTML that
  * shows them, and its receipt, whose echo says the rest arrived. An event
  * each, in that order, an empty one left out, so no caller can send a value
  * twice or HTML ahead of what it reads (architecture doc §0a).
  *
  * The receipt is the cursor, the variables committed and the asks ended (ADR
  * 0011, 0025).
  */
private[runtime] final case class Send(
    signals: Map[SignalId, Json] = Map.empty,
    html: List[Patch] = Nil,
    receipt: Map[SignalId, Json] = Map.empty
) {

  def isEmpty: Boolean = signals.isEmpty && html.isEmpty && receipt.isEmpty

  /** One send of both: of a value in each, `that`'s. */
  def ++(that: Send): Send =
    if (that.isEmpty) this
    else if (isEmpty) that
    else
      Send(signals ++ that.signals, html ::: that.html, receipt ++ that.receipt)

  lazy val frames: List[SseFrame] =
    if (html.isEmpty) Send.event(signals ++ receipt)
    else Send.event(signals) ::: Send.events(html) ::: Send.event(receipt)
}

private[runtime] object Send {

  val empty: Send = Send()

  given Monoid[Send] = Monoid.instance(empty, _ ++ _)

  private def event(values: Map[SignalId, Json]): List[SseFrame] =
    if (values.isEmpty) Nil else List(Datastar.patchSignals(values))

  /** Adjacent morphs as one event, never across an insert or remove: a later
    * morph may target what the insert created.
    */
  private def events(patches: List[Patch]): List[SseFrame] =
    patches
      // A run of morphs, newest first, is written as one event unjoined.
      .foldLeft(List.empty[Either[List[String], Patch]]) {
        case (Left(morphs) :: rest, Patch.Morph(next)) =>
          Left(next :: morphs) :: rest
        case (acc, Patch.Morph(html)) => Left(List(html)) :: acc
        case (acc, one)               => Right(one) :: acc
      }
      .reverse
      .map {
        case Left(morphs) => Datastar.patchElements(morphs.reverse)
        case Right(one)   => one.toSse
      }
}
