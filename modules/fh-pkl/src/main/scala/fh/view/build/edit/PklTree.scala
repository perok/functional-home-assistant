package fh.view.build.edit

import org.pkl.parser.syntax.generic.{Node, NodeType}

import scala.jdk.CollectionConverters.*

/** Reading the tree Pkl's parser makes of a text, which has its comments and
  * its punctuation too. Offsets are UTF-16's.
  */
private[edit] object PklTree {

  def start(node: Node): Int = node.span.charIndex
  def end(node: Node): Int = start(node) + node.span.length

  def textOf(node: Node, text: String): String =
    text.substring(start(node), end(node))

  def child(node: Node, kind: NodeType): Option[Node] =
    Option(node.findChildByType(kind))

  def childrenOf(node: Node): List[Node] = node.children.asScala.toList

  /** [[childrenOf]] but for the comments. */
  def partsOf(node: Node): List[Node] = childrenOf(node).filterNot(isComment)

  def isComment(node: Node): Boolean = node.`type` match {
    case NodeType.LINE_COMMENT | NodeType.BLOCK_COMMENT |
        NodeType.DOC_COMMENT =>
      true
    case _ => false
  }
}
