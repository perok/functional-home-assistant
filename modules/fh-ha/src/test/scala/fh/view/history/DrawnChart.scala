package fh.view.history

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser

import java.time.Instant
import scala.jdk.CollectionConverters.*

/** Reads a drawn chart's SVG back. */
object DrawnChart {

  val t0 = Instant.parse("2026-09-19T12:00:00Z")
  def at(s: Long) = t0.plusSeconds(s)

  final case class Text(x: Double, y: Double, content: String)

  def parsed(svg: String): Document = Jsoup.parse(svg, "", Parser.xmlParser)

  def texts(svg: String, anchor: String): List[Text] =
    parsed(svg)
      .select(s"g[text-anchor=$anchor] text")
      .asScala
      .toList
      .map(t => Text(t.attr("x").toDouble, t.attr("y").toDouble, t.text))

  /** The line's corners, its runs apart. */
  def line(svg: String): List[List[(Double, Double)]] = {
    val d = parsed(svg).select("path[stroke-width=2]").attr("d")
    val number = "-?[0-9.]+"
    s"M$number $number|H$number|V$number".r
      .findAllIn(d)
      .toList
      .foldLeft(List.empty[List[(Double, Double)]]) { (runs, step) =>
        val value = step.drop(1)
        (step.head, runs) match
          case ('H', run :: rest) =>
            ((value.toDouble, run.head._2) :: run) :: rest
          case ('V', run :: rest) =>
            ((run.head._1, value.toDouble) :: run) :: rest
          case _ =>
            val Array(x, y) = value.split(' ').map(_.toDouble): @unchecked
            List(x -> y) :: runs
      }
      .map(_.reverse)
      .reverse
  }
}
