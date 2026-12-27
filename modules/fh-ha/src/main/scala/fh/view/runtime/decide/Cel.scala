package fh.view.runtime.decide

import fh.view.runtime.homeassistant.EntityState
import fh.view.model.{SlotValue, ValueType}

import dev.cel.bundle.{CelFactory, CelFunction}
import dev.cel.common.CelAbstractSyntaxTree
import dev.cel.common.ast.CelExpr
import dev.cel.common.navigation.CelNavigableAst
import dev.cel.common.types.{
  CelKind,
  CelType,
  CelTypeProvider,
  ListType,
  MapType,
  OptionalType,
  SimpleType,
  StructType
}
import dev.cel.common.values.{NullValue, StructValue}
import dev.cel.compiler.CelCompiler
import dev.cel.extensions.{CelExtensions, CelOptionalLibrary}
import dev.cel.parser.CelStandardMacro.{
  ALL,
  EXISTS,
  FILTER,
  HAS,
  MAP,
  MAP_FILTER
}
import dev.cel.runtime.{CelRuntimeLibrary, CelVariableResolver}

import java.util.Optional
import scala.jdk.CollectionConverters.*

/** CEL on the planner runtime, compiled once at validation. Bindings are
  * `value` (the value before the step, typed as it; a CEL source has none),
  * `dashboard_slug` (ADR 0023) and `time_zone` (the process's zone, which
  * Supervisor sets to HA's), plus the named inputs the expression reads, typed.
  * A whole entity is the struct `fh.Entity`.
  *
  * Two helpers: `str(x)` renders numbers through [[numToString]], so the engine
  * and the `Simple` tier cannot drift, and lists as `[a,b]`; `num(x)` parses a
  * numeric string and errors on anything else, so the card shows the failure
  * rather than a blank.
  *
  * Compiler and runtime are shared process-wide: compilation is idempotent and
  * each evaluation takes its own resolver.
  */
object Cel {

  // By class name, to avoid coupling to a values class for one sentinel.
  private def isNullValue(v: Any): Boolean =
    v == null || v.getClass.getName == "dev.cel.common.values.NullValue"

  type Program = dev.cel.runtime.CelRuntime.Program

  /** Both sides of `StepsSuite`'s byte-equality, so one definition. */
  private[view] def numToString(d: Double): String =
    if (d.isNaN || d.isInfinite) d.toString
    else if (d == Math.rint(d) && Math.abs(d) < 1e15) d.toLong.toString
    else
      // The Java `valueOf`, not Scala's `BigDecimal`, which allocates a
      // `MathContext` per value; byte-identical (checked over 500k doubles).
      java.math.BigDecimal
        .valueOf(d)
        .setScale(10, java.math.RoundingMode.HALF_UP)
        .stripTrailingZeros
        .toPlainString

  private def stringLike(v: Any): String = v match
    case xs: java.util.List[?] =>
      val it = xs.iterator()
      val sb = new java.lang.StringBuilder("[")
      while (it.hasNext) {
        if (sb.length() > 1) {
          sb.append(",")
          ()
        }
        sb.append(stringLike(it.next()))
        ()
      }
      sb.append("]").toString
    // Deliberately differs from a bare list result, which renders `[a, b]`.
    case scalar => stringify(scalar)

  private def parseNum(v: Any): java.lang.Double = v match
    case n: java.lang.Number =>
      n.doubleValue
    case s: String =>
      try java.lang.Double.parseDouble(s)
      catch
        case _: NumberFormatException =>
          throw new IllegalArgumentException(s"cannot parse number: \"$s\"")
    case other =>
      throw new IllegalArgumentException(s"cannot parse number: $other")

  private def dynFunction(name: String, result: CelType)(
      f: Object => Object
  ): CelFunction =
    CelFunction
      .newBuilder(name)
      .addGlobalOverload(result, SimpleType.DYN, classOf[Object], f(_))
      .build()

  private val str = dynFunction("str", SimpleType.STRING)(stringLike)
  private val num = dynFunction("num", SimpleType.DOUBLE)(parseNum)

  private val entityType: StructType = StructType.create(
    "fh.Entity",
    com.google.common.collect.ImmutableSet
      .of("state", "attr", "entity_id", "domain"),
    {
      case "state" | "entity_id" | "domain" =>
        Optional.of[CelType](SimpleType.STRING)
      case "attr" =>
        Optional.of[CelType](MapType.create(SimpleType.STRING, SimpleType.DYN))
      case _ => Optional.empty[CelType]()
    }
  )

  private val types = new CelTypeProvider {
    def types(): com.google.common.collect.ImmutableCollection[CelType] =
      com.google.common.collect.ImmutableList.of(entityType)
    def findType(name: String): Optional[CelType] =
      if (name == entityType.name) Optional.of(entityType) else Optional.empty()
  }

  /** An entity as CEL reads it, built once per state
    * ([[EntityState.celValue]]).
    */
  private[runtime] final class EntityValue(e: EntityState)
      extends StructValue[String, EntityValue] {
    def celType(): CelType = entityType
    def select(field: String): Object = field match
      case "state"     => e.state
      case "attr"      => e.javaAttributes
      case "entity_id" => e.entityId
      case "domain"    => e.domain
      case other => throw new IllegalArgumentException(s"no field '$other'")
    def find(field: String): Optional[Object] = Optional.of(select(field))
    def isZeroValue(): Boolean = false
    def value(): EntityValue = this
    override def toString: String = e.entityId
  }

  // A library missing at runtime still compiles, then fails at eval.
  private val libraries = List(
    CelExtensions.strings(),
    CelExtensions.lists(),
    CelExtensions.math(),
    CelExtensions.comprehensions(),
    CelOptionalLibrary.INSTANCE
  )

  val DashboardSlug: String = "dashboard_slug"

  private val cel: dev.cel.bundle.Cel = CelFactory
    .plannerCelBuilder()
    .setTypeProvider(types)
    .setStandardMacros(HAS, ALL, EXISTS, MAP, MAP_FILTER, FILTER)
    .addCompilerLibraries((CelExtensions.bindings() :: libraries)*)
    // Spread as-is, the intersection erases to its first type: a
    // `CelCompilerLibrary[]`, and a ClassCastException at init.
    .addRuntimeLibraries(libraries.map(l => l: CelRuntimeLibrary)*)
    .addVar(DashboardSlug, SimpleType.STRING)
    .addVar("time_zone", SimpleType.STRING)
    .addFunctions(str, num)
    .build()

  // The compile-time optimizers are declined (ADR 0027).

  /** Read once: a running server does not follow a later change of HA's zone.
    */
  private val timeZone: String = java.time.ZoneId.systemDefault.getId

  /** Every expression may read these, so a named input may not take one. The
    * site's frame alone binds [[DashboardSlug]], to the dashboard shown in it.
    */
  val fixedNames: Set[String] = Set("value", DashboardSlug, "time_zone")

  /** A CEL source and the typed names it compiles against: the named inputs it
    * reads, empty for nearly every slot, and the type its `value` is declared
    * as, `None` for a CEL source, which has none.
    */
  final case class Key(
      src: String,
      env: List[(String, ValueType)] = Nil,
      value: Option[ValueType] = Some(ValueType.Entity)
  )

  def parse(src: String): Either[String, Program] = parse(Key(src))

  def parse(key: Key): Either[String, Program] =
    parse(key.src, key.env, key.value)

  def resultType(key: Key): Either[String, ValueType] =
    resultType(key.src, key.env, key.value)

  /** Over a whole entity, as a node variable's start is. Never throws into the
    * render: a failure returns its message.
    */
  def run(
      program: Program,
      entity: EntityState,
      dashboardSlug: String
  ): String =
    SlotValue.text(runValue(program, entity.celValue, dashboardSlug))

  /** `env`: the named inputs the source reads, declared beside [[fixedNames]]
    * so a name the node does not declare fails here.
    */
  def parse(
      src: String,
      env: List[(String, ValueType)],
      value: Option[ValueType]
  ): Either[String, Program] =
    compiled(src, env, value).map(ast => cel.createProgram(ast))

  /** What `src` produces, or why it does not compile. A result no step or slot
    * takes (a map, a timestamp) is refused here.
    */
  def resultType(
      src: String,
      env: List[(String, ValueType)],
      value: Option[ValueType]
  ): Either[String, ValueType] =
    compiled(src, env, value).flatMap(ast =>
      valueTypeOf(ast.getResultType).toRight(
        s"yields a ${ast.getResultType.name}, which a card cannot show — " +
          "make it text, `str(…)` or `string(…)`"
      )
    )

  private def compiled(
      src: String,
      env: List[(String, ValueType)],
      value: Option[ValueType]
  ): Either[String, CelAbstractSyntaxTree] = {
    val trimmed = src.trim
    if (trimmed.isEmpty) Left("empty transform expression")
    else
      asts.getOrElseUpdate(
        (trimmed, env, value), {
          val result = compilerWith(env, value).compile(trimmed)
          if (result.hasError) Left(s"invalid CEL: ${result.getErrorString}")
          else Right(result.getAst)
        }
      )
  }

  /** Each source is typed once per node that reads it and compiled again for
    * the renderer, and a dump refresh validates every dashboard anew: a check
    * against its own compiler, per set of typed names, is most of `validate`
    * (`ValidateBench`).
    */
  // ponytail: process-wide LRUs sized for a few houses' worth of sources;
  // per-validation scoping if one process ever serves many unrelated sites.
  private val asts =
    Lru[(String, List[(String, ValueType)], Option[ValueType]), Either[
      String,
      CelAbstractSyntaxTree
    ]](1024)
  private val compilers =
    Lru[(List[(String, ValueType)], Option[ValueType]), CelCompiler](128)

  private final class Lru[K, V](max: Int) {
    private val m = new java.util.LinkedHashMap[K, V](16, 0.75f, true) {
      override def removeEldestEntry(e: java.util.Map.Entry[K, V]): Boolean =
        size > max
    }
    def getOrElseUpdate(k: K, v: => V): V =
      m.synchronized(m.get(k)) match
        case null =>
          val made = v
          m.synchronized { m.put(k, made); () }
          made
        case hit => hit
  }

  /** An optional is `dyn`: it renders as what it holds, or `""`. */
  private def valueTypeOf(t: CelType): Option[ValueType] = t match
    case _: OptionalType => Some(ValueType.Dyn)
    case _               =>
      t.kind match
        case CelKind.STRING                  => Some(ValueType.Text)
        case CelKind.BOOL                    => Some(ValueType.Bool)
        case CelKind.INT | CelKind.UINT      => Some(ValueType.Int)
        case CelKind.DOUBLE                  => Some(ValueType.Real)
        case CelKind.DYN | CelKind.NULL_TYPE => Some(ValueType.Dyn)
        case CelKind.LIST                    =>
          valueTypeOf(t.parameters.get(0)).map(ValueType.List(_))
        case CelKind.STRUCT if t.name == entityType.name =>
          Some(ValueType.Entity)
        case _ => None

  private def compilerWith(
      env: List[(String, ValueType)],
      value: Option[ValueType]
  ): CelCompiler =
    if (env.isEmpty && value.isEmpty) cel
    else
      compilers.getOrElseUpdate(
        (env, value),
        // Declared for every expression already, as the text it is bound to.
        (value.map("value" -> _).toList ++ env.filterNot(_._1 == DashboardSlug))
          .foldLeft(cel.toCompilerBuilder()) { case (b, (name, ty)) =>
            b.addVar(name, celType(ty))
          }
          .build()
      )

  private def celType(t: ValueType): CelType = t match
    // A fetch input is read as its series, never through a json step.
    case ValueType.Text | ValueType.TextRaw | ValueType.Json =>
      SimpleType.STRING
    case ValueType.Int      => SimpleType.INT
    case ValueType.Real     => SimpleType.DOUBLE
    case ValueType.Bool     => SimpleType.BOOL
    case ValueType.Dyn      => SimpleType.DYN
    case ValueType.Entity   => entityType
    case ValueType.List(of) => ListType.create(celType(of))

  /** The names `src` reads, from its parse alone — no declarations needed, and
    * a word inside a string literal is not one. Empty when it does not parse,
    * which [[parse]] reports.
    */
  def identifiers(src: String): Set[String] =
    // Asked per CEL by typing, binding and the input checks alike.
    names.getOrElseUpdate(
      src, {
        val result = cel.parse(src.trim)
        if (result.hasError) Set.empty
        else {
          val b = Set.newBuilder[String]
          CelNavigableAst
            .fromAst(result.getAst)
            .getRoot
            .allNodes()
            .forEach { n =>
              if (n.expr().exprKind().getKind == CelExpr.ExprKind.Kind.IDENT)
                b += n.expr().ident().name()
            }
          b.result()
        }
      }
    )

  private val names = Lru[String, Set[String]](1024)

  /** The fields of an entity `src` reads as `value`, when every use of `value`
    * is `value.state`, `value.attr.k`, `has(value.attr.k)`, `value.attr[?'k']`,
    * `value.attr['k']` or `'k' in value.attr` (`entity_id` and `domain` are
    * fixed for an entity id and name nothing); `None` when any other use could
    * read more: `value` passed whole, `value.attr` alone, a computed key. Also
    * `None` when it names no field, so a reader still hears the entity appear
    * and go. From the parse alone, as [[identifiers]].
    */
  def valueFields(src: String): Option[Set[Field]] =
    narrowed.getOrElseUpdate(
      src, {
        val result = cel.parse(src.trim)
        if (result.hasError) None
        else {
          val out = Set.newBuilder[Field]
          if (narrows(result.getAst.getExpr, out)) {
            val fields = out.result()
            Option.when(fields.nonEmpty)(fields)
          } else None
        }
      }
    )

  private val narrowed = Lru[String, Option[Set[Field]]](1024)

  private def isValue(e: CelExpr): Boolean =
    e.exprKind().getKind() == CelExpr.ExprKind.Kind.IDENT &&
      e.ident().name() == "value"

  private def isValueAttr(e: CelExpr): Boolean =
    e.exprKind().getKind() == CelExpr.ExprKind.Kind.SELECT &&
      e.select().field() == "attr" && isValue(e.select().operand())

  /** Whether every use of `value` under `e` is a narrowable one, the fields of
    * those added to `out`.
    */
  private def narrows(
      e: CelExpr,
      out: collection.mutable.Builder[Field, ?]
  ): Boolean = {
    import CelExpr.ExprKind.Kind
    def all(es: java.lang.Iterable[CelExpr]): Boolean =
      es.asScala.forall(narrows(_, out))
    e.exprKind().getKind() match
      case Kind.IDENT  => !isValue(e)
      case Kind.SELECT =>
        val s = e.select()
        if (isValue(s.operand()))
          s.field() match
            case "state"                => out += Field.State; true
            case "entity_id" | "domain" => true
            case _                      => false
        else if (isValueAttr(s.operand())) {
          out += Field.Attr(s.field()); true
        } else narrows(s.operand(), out)
      case Kind.CALL =>
        val c = e.call()
        val args = c.args()
        def literalKey(k: CelExpr): Boolean =
          k.exprKind().getKind() == Kind.CONSTANT &&
            k.constant().getKind() ==
            dev.cel.common.ast.CelConstant.Kind.STRING_VALUE
        // `value.attr[?'k']`, `value.attr['k']` and `'k' in value.attr` each
        // depend on attribute k alone.
        if (
          args.size == 2 && (
            ((c.function() == "_[?_]" || c.function() == "_[_]") &&
              isValueAttr(args.get(0)) && literalKey(args.get(1))) ||
              (c.function() == "@in" && literalKey(args.get(0)) &&
                isValueAttr(args.get(1)))
          )
        ) {
          val key = if (c.function() == "@in") args.get(0) else args.get(1)
          out += Field.Attr(key.constant().stringValue()); true
        } else
          (!c.target().isPresent || narrows(c.target().get(), out)) && all(args)
      case Kind.LIST   => all(e.list().elements())
      case Kind.STRUCT =>
        e.struct().entries().asScala.forall(en => narrows(en.value(), out))
      case Kind.MAP =>
        e.map()
          .entries()
          .asScala
          .forall(en => narrows(en.key(), out) && narrows(en.value(), out))
      case Kind.COMPREHENSION =>
        val c = e.comprehension()
        // A loop variable named `value` shadows the entity inside its body.
        val shadows =
          Set(c.iterVar(), c.iterVar2(), c.accuVar()).contains("value")
        !shadows && List(
          c.iterRange(),
          c.accuInit(),
          c.loopCondition(),
          c.loopStep(),
          c.result()
        ).forall(narrows(_, out))
      case _ => true
  }

  private final class Resolver(
      value: Object,
      slug: String,
      values: Map[String, Object]
  ) extends CelVariableResolver {
    def find(name: String): Optional[Object] = name match {
      case "value"       => Optional.of(value)
      case DashboardSlug =>
        Optional.of[Object](values.getOrElse(DashboardSlug, slug))
      case "time_zone" => Optional.of[Object](timeZone)
      case other       =>
        values.get(other).fold(Optional.empty[Object]())(Optional.of(_))
    }
  }

  /** A value as CEL reads it: an absent attribute is CEL's `null`, and a
    * present list a Java one.
    */
  def arg(v: Any): Object = v match
    case null        => NullValue.NULL_VALUE
    case xs: List[?] =>
      val out = new java.util.ArrayList[Object](xs.size)
      xs.foreach(x => out.add(arg(x)))
      out
    case o: Object => o
    // Every JVM value is an Object; the compiler cannot see that of `Any`.
    case other => String.valueOf(other)

  /** The result as the engine gives it, for the next step; a failure returns
    * its message, contained to the card.
    */
  def eval(
      program: Program,
      value: Any,
      dashboardSlug: String,
      values: Map[String, Object] = Map.empty
  ): Any =
    try program.eval(new Resolver(arg(value), dashboardSlug, values))
    catch case e: Exception => s"cel error: ${errorText(e)}"

  /** Keeps a `bool` result boolean; a failure's message stays a String. */
  def runValue(
      program: Program,
      value: Any,
      dashboardSlug: String,
      values: Map[String, Object] = Map.empty
  ): SlotValue =
    eval(program, value, dashboardSlug, values) match
      case b: java.lang.Boolean => b.booleanValue
      case other                => stringify(other)

  /** Also the `Simple` tier's renderer, so the two cannot drift. Null and an
    * empty `Optional` both render `""`; without the latter case the DOM shows
    * `Optional.empty`.
    */
  private[view] def stringify(result: Any): String = result match
    case n if isNullValue(n)  => ""
    case o: Optional[?]       => if (o.isPresent) stringify(o.get) else ""
    case s: String            => s
    case b: java.lang.Boolean => b.toString
    case l: java.lang.Long    => l.toString
    case i: java.lang.Integer => i.toString
    case n: java.lang.Number  => numToString(n.doubleValue)
    case other                => String.valueOf(other)

  private def errorText(e: Throwable): String =
    Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)
}
