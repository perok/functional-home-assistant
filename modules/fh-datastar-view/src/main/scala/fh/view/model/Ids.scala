package fh.view.model

/** The id kinds, kept apart by type (ADR 0022): a pull renders the ids of the
  * places the log holds, so a DOM id taken for a [[NodeId]] is a permanent,
  * silent hole. [[NodeId]] -> [[DomId]] is one-way
  * ([[fh.view.runtime.Renderer.elementId]]).
  *
  * `<: String`, since interpolation and prefix tests are harmless; what the
  * bound forbids is a bare `String` or a `DomId` where a `NodeId` is wanted.
  */
opaque type NodeId <: String = String

object NodeId {

  /** Minted by [[TreeIndex]]'s walk through `LayoutNode`'s id functions;
    * everywhere else it only re-reads an id one of those minted.
    */
  private[view] def derived(s: String): NodeId = s
}

/** A node known to be a candidate set, at any depth. The only way to get one
  * for an arbitrary id is [[fh.view.runtime.MemberGraph.setContainer]]: asking
  * the static index instead missed nested sets and silently emitted no patches.
  *
  * Consumers are protected; the mint is a guardrail, not a proof — a `Fill.Set`
  * is an ordinary case class, and `TestIds.setId` fabricates one on purpose.
  */
opaque type SetId <: NodeId = String

object SetId {

  /** `set` is not read: it is evidence the caller has a reason to mint. */
  private[view] def of(
      id: NodeId,
      @annotation.unused set: Fill.Set | Ready.SetFill
  ): SetId = id
}

/** A materialised member; minted only by [[fh.view.runtime.MemberGraph]], from
  * a member's node.
  */
opaque type MemberId <: NodeId = String

object MemberId {
  private[view] def of(id: NodeId): MemberId = id
}

/** A patch target: a node's `.fh-cell` or a pick's host. Never a log key.
  */
opaque type DomId <: String = String

object DomId {

  private[view] def derived(s: String): DomId = s

  extension (d: DomId) {
    def selector: String = "#" + d
  }
}

/** A Datastar signal name (ADR 0017): neither an element nor a log key, and as
  * a bare `String` it reads like the node id it derives from.
  */
opaque type SignalId <: String = String

object SignalId {

  /** The one constructor, called where a name is minted
    * ([[fh.view.runtime.Renderer.signalName]] for a node's, `VarKey` for a
    * variable's, `Server` for the cursor and the shell's); any other derivation
    * is a binding nothing will patch.
    *
    * '''A dot nests''': the frame writer reads `a.b` as `{"a":{"b":..}}`, so a
    * minted name may hold a dot only as a separator it means. No segment of one
    * has a dot in it, because what feeds a segment is a plain token
    * (`Validate`: variable names, authored ids, region names;
    * `Dashboard.sanitize`: member ids), which is why no name needs escaping.
    */
  private[view] def derived(s: String): SignalId = s

  extension (id: SignalId) {

    /** A dot always separates segments: frames nest by these. One owner for the
      * format, so builder and nester cannot drift. An `Array`, because
      * `Datastar.pathsOf` sorts and indexes it per signal per node.
      */
    def segments: Array[String] = (id: String).split('.')
  }
}

/** Bytes or a real boolean. Only a real `false` turns a boolean attribute off:
  * `""` sets one, and the string `"false"` is a truthy Mustache section, which
  * would disable the control in the plain form. A union rather than an ADT: no
  * allocation per value on every paint.
  */
type SlotValue = String | Boolean | Double

object SlotValue {

  def text(v: SlotValue): String = v match
    case s: String  => s
    case b: Boolean => b.toString
    case d: Double  => number(d)

  /** As JavaScript and CEL print it: a whole number has no `.0`. */
  def number(d: Double): String =
    if (d.isWhole && d.abs < 1e15) d.toLong.toString else d.toString

  /** Boxed, not stringified: mustache.java drives a section off
    * `java.lang.Boolean`.
    */
  def scoped(v: SlotValue): AnyRef = v match
    case s: String  => s
    case b: Boolean => java.lang.Boolean.valueOf(b)
    case d: Double  => number(d)

  /** As `data-class` reads it, so the document form agrees with the binding. */
  def truthy(v: SlotValue): Boolean = v match
    case s: String  => s.nonEmpty
    case b: Boolean => b
    case d: Double  => d != 0

  /** A boolean stays a JSON boolean: the string `"false"` is truthy in every
    * binding.
    */
  def json(v: SlotValue): io.circe.Json = v match
    case b: Boolean => io.circe.Json.fromBoolean(b)
    case d: Double  => io.circe.Json.fromDoubleOrString(d)
    case s: String  => io.circe.Json.fromString(s)
}
