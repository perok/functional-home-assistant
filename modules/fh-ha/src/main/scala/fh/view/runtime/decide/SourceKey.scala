package fh.view.runtime.decide

import fh.view.model.{EntityRead, Part}

/** What of an entity a source key names: its state, or one attribute. */
enum Field derives CanEqual:
  case State
  case Attr(name: String)

/** What a source can be asked about. An [[Entity]] key means the entity as a
  * whole moved (it appeared or was removed), which every reader of it hears; a
  * [[Field]] key means one field did, which that field's readers and the
  * entity's whole readers hear. A [[Fetch]] key means an answer to the fetch
  * may have moved: its provider logs it without fetching.
  */
enum SourceKey derives CanEqual:
  case Entity(id: String)
  case Field(id: String, field: fh.view.runtime.decide.Field)
  case Var(key: VarKey)
  case Fetch(key: fh.view.fetch.FetchKey)

  /** Pick `n`'s case changed (its number among the branches): logged by its
    * owner, the step in the snapshot's derived log or a session in its own.
    */
  case Pick(n: Int)

  /** The `valueWhile` numbered `n` changed, logged as a [[Pick]] is: at any
    * node, as a session's are decided per node.
    */
  case Gate(n: Int)

  /** Aggregate `n`'s answer changed, whatever moved its candidates: logged by
    * its owner.
    */
  case Aggregate(n: Int)

  /** Member `n` (its number among every set's) came into its set's view, left
    * it, moved or switched clause: logged by its set's owner.
    */
  case Member(n: Int)

  /** Set `n` changed more than its members are worth placing one by one: its
    * host is filled.
    */
  case Set(n: Int)

  /** A new renderer for the dashboard `slug`: a page painted before it is
    * repainted, since nothing in the log says what painted it.
    */
  case Dashboard(slug: String)

object SourceKey:

  /** The key a read is indexed under: a field where the build knows it, the
    * entity where it does not.
    */
  def of(read: EntityRead): SourceKey = read match
    case (id, Part.State)      => Field(id, fh.view.runtime.decide.Field.State)
    case (id, Part.Attr(name)) =>
      Field(id, fh.view.runtime.decide.Field.Attr(name))
    case (id, Part.Whole) => Entity(id)
