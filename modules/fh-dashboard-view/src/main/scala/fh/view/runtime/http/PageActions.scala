package fh.view.runtime.http

import api.homeassistant.{ServiceTarget, Unanswered}
import cats.data.EitherT
import cats.effect.{Deferred, IO, Ref, Unique}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fh.view.runtime.decide.{Shared, Steps, VarKey}
import fh.view.runtime.homeassistant.ServiceCalls
import fh.view.runtime.render.{Datastar, Renderer, Send}
import fh.view.runtime.session.{
  LiveSite,
  PagePart,
  RendererState,
  Session,
  SessionState,
  SessionSteps,
  Sessions,
  Snapshots
}
import fh.view.FHError
import fh.view.fetch.{FetchKey, ProviderCommand}
import fh.view.auth.{AuthGate, Requirement}
import fh.view.model.{
  CallDecl,
  CallField,
  CallId,
  Choosing,
  NodeId,
  PagePath,
  Ready,
  Role,
  Shown,
  SignalId,
  SlotValue,
  Value,
  ValueType
}
import io.circe.{Decoder, Json, JsonObject}
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.typelevel.log4cats.Logger

import scala.concurrent.duration.FiniteDuration

import PageActions.StepEnd
import PageWire.*

/** What a page posts: a tap, which is a service call or this viewer's choice of
  * a variable, and Back or Forward. A refusal is an answer the page can show
  * ([[actionRefused]]).
  */
private[runtime] final class PageActions(
    services: ServiceCalls,
    gate: AuthGate,
    site: LiveSite,
    sessions: Sessions,
    snapshots: Snapshots,
    steps: SessionSteps,
    supervisor: Supervisor[IO],
    windows: Server.SessionWindows,
    logger: Logger[IO]
) {

  // Each control's newest running call, by its page's `conn` and its node: an
  // older one failing is not that control's outcome.
  private val running =
    Ref.unsafe[IO, Map[(Option[String], Option[String]), Unique.Token]](
      Map.empty
    )

  /** Refused unless this dashboard declares the call and the pressed node
    * places it; then the server runs its own evaluation of it now, the posted
    * values being the one client input (ADR 0023). A missing or failed
    * dashboard permits nothing.
    */
  def tapCall(
      req: Request[IO],
      slug: String,
      id: CallId,
      body: PageActions.CallBody
  ): IO[Response[IO]] =
    gate.handleRequirement(req, Requirement.FromSite(Shown.Island(slug)))(
      (site.permissionFor(slug), gate.of(req)).flatMapN { (permission, user) =>
        permission.callOf(user, id) match
          case None =>
            actionRefused(req, s"no tap on this dashboard makes the call $id")
          case Some(call) =>
            pressAt(req, slug).flatMap {
              case Left(why)               => actionRefused(req, why)
              case Right((renderer, node)) =>
                // The ask the page wrote as the press started, which a refusal
                // ends (ADR 0025): only a lone choice writes one.
                val pending = call match
                  case Ready.SetVarCall(d) =>
                    renderer.vars.keyAt(node, d.variable).map(_.pendingSignal)
                  case _ => None
                (for
                  posted <- EitherT.fromEither[IO](
                    PageActions.postedValues(call.decl, body.posted)
                  )
                  asked <- EitherT(
                    placedAt(slug, renderer, node, id)(
                      asked(call, renderer, node, posted, body)
                    )
                  )
                yield asked).foldF(
                  actionRefused(req, _, pending),
                  inTurn(req, slug, body.conn, renderer, pending, _)
                )
            }
      }
    )

  /** What each step of `call` asks as the press finds it, all of it read at
    * once: a later step is not decided anew once an earlier one is done.
    */
  private def asked(
      call: Ready.Call,
      renderer: Renderer,
      node: NodeId,
      posted: Map[String, Any],
      body: PageActions.CallBody
  )(
      c: Ready.Component,
      placed: Ready.Placed,
      at: Shared
  ): Either[String, List[PageActions.Asked]] =
    call.steps
      .traverse {
        case s: Ready.ServiceCall =>
          renderer.press(s, at, posted).map(PageActions.Asked.Service(_))
        case Ready.SetVarCall(d) =>
          (
            renderer.vars
              .keyAt(node, d.variable)
              .toRight(
                s"no node at or above $node declares the variable '${d.variable}'"
              ),
            d.value.traverse(PageActions.chosen(_, posted)),
            body.conn.toRight("missing conn")
          ).mapN(PageActions.Asked.Choice(_, _, _))
        case Ready.CommandCall(d) =>
          (
            posted
              .get(d.input.key)
              .collect { case j: Json => j }
              .toRight(s"the press posted no '${d.input.key}'"),
            body.conn.toRight("missing conn")
          ).mapN(PageActions.Asked.Command(d.command, _, _))
      }
      .flatMap(asked =>
        PageActions
          .seenRefusal(renderer.seenNow(placed.seen, c, at), body.seen)
          .toLeft(asked)
      )

  /** The steps of one press, each once the one before it is done. */
  private def inTurn(
      req: Request[IO],
      slug: String,
      conn: Option[String],
      renderer: Renderer,
      pending: Option[String],
      asked: List[PageActions.Asked]
  ): IO[Response[IO]] =
    asked
      .foldM(StepEnd.done)((before, step) =>
        if (!before.goesOn) IO.pure(before)
        else
          (step match
            case PageActions.Asked.Service(p) => send(req, slug, conn, p)
            case PageActions.Asked.Choice(key, value, conn) =>
              choose(req, slug, renderer, key, value, conn, pending)
            case PageActions.Asked.Command(command, input, conn) =>
              run(req, command, input, conn)
          ).map(end => end.copy(told = end.told.orElse(before.told)))
      )
      .flatMap(_.told.fold(NoContent())(Ok(_)))

  /** This viewer's choice of a node variable, declared at the nearest node
    * above the pressed one that declares it (issue #209), in its island or one
    * around it. One step over the page's parts, since any of them may read it
    * ([[SessionSteps.choose]]).
    */
  private def choose(
      req: Request[IO],
      slug: String,
      renderer: Renderer,
      key: VarKey,
      value: Option[String],
      conn: String,
      pending: Option[String]
  ): IO[StepEnd] = {
    def refused(why: String) =
      IO.pure(
        StepEnd(
          Some(PageActions.actionSignals(req, why, pending)),
          goesOn = false
        )
      )
    inSession(
      _.showing(slug).isDefined,
      part => if (part.slug == slug) IO.pure(renderer) else servedOf(part),
      conn,
      gone = refused(PageActions.NotConnectedMessage),
      left = refused(PageActions.WrongSlugMessage),
      refused,
      ran = IO.pure(StepEnd.done)
    )(steps.choose(key, value))
  }

  /** A command of a provider of the page's own, for an admin as its fetches are
    * ([[Snapshots.answerFor]]). Outside the session's steps: what it moves
    * comes in one of those, as a fetch's new answer.
    */
  private def run(
      req: Request[IO],
      command: ProviderCommand,
      input: Json,
      conn: String
  ): IO[StepEnd] =
    (gate.roleOf(req), sessions.get(conn))
      .flatMapN {
        case (Role.Admin, Some(session)) =>
          session.state
            .map(_.parts.head.fetches)
            .flatMap(
              _.liftTo[IO](FHError.badCondition("this page has no providers"))
            )
            .flatMap(_.run(command, input))
            .map(out =>
              StepEnd(PageActions.outputSignals(req, out), goesOn = true)
            )
        case (Role.Admin, None) =>
          IO.raiseError(FHError.badCondition(PageActions.NotConnectedMessage))
        case _ =>
          IO.raiseError(FHError.badCondition("only an admin may do that"))
      }
      .recover {
        case e: FHError if e.status < 500 =>
          StepEnd(
            Some(PageActions.actionSignals(req, e.message, None)),
            goesOn = false
          )
      }

  /** The pressed node, the client's claim, and the dashboard's renderer. */
  private def pressAt(
      req: Request[IO],
      slug: String
  ): IO[Either[String, (Renderer, NodeId)]] =
    req.uri.query.params.get(PageWire.NodeParam).map(NodeId.derived) match
      case None       => IO.pure(Left("the press names no node"))
      case Some(node) =>
        site.rendererFor(slug).flatMap {
          case None =>
            IO.raiseError(FHError.unavailable(s"island '$slug' is not live"))
          case Some(renderer) => IO.pure(Right(renderer -> node))
        }

  /** `f` over the call `id` as `node` places it now: a set member is its
    * current clause, so a page drawn from another one is refused here when that
    * clause's call differs, and by `seen` when both declare the same call.
    */
  private def placedAt[A](
      slug: String,
      renderer: Renderer,
      node: NodeId,
      id: CallId
  )(
      f: (Ready.Component, Ready.Placed, Shared) => Either[String, A]
  ): IO[Either[String, A]] =
    snapshots
      .snapshotOf(slug, renderer)
      .flatMap(snapshots.decided(renderer, _) { at =>
        renderer
          .componentAt(node, at)
          .flatMap(c => c.calls.values.find(_.id == id).map(c -> _))
          .toRight(s"the node $node does not place the call $id")
          .flatMap((c, placed) => f(c, placed, at))
      })
      .map(_._1)

  private def send(
      req: Request[IO],
      slug: String,
      conn: Option[String],
      p: Renderer.Pressed
  ): IO[StepEnd] =
    p.service.split('/') match {
      case Array(domain, service) =>
        p.target.fold(Some(ServiceTarget.Nothing))(
          ServiceTarget.of(_, p.exclude)
        ) match {
          case Some(target) =>
            callService(
              p.service,
              services.call(
                req,
                domain,
                service,
                target,
                Json.fromFields(
                  p.data.toList.map((k, v) => k -> PageActions.json(v))
                )
              ),
              req,
              slug,
              conn
            )
          // Named, and nothing there: nothing to act on is already the state asked for.
          case None => IO.pure(StepEnd.done)
        }
      case _ =>
        IO.pure(
          StepEnd(
            Some(
              PageActions.actionSignals(
                req,
                s"the service '${p.service}' is not domain/service",
                None
              )
            ),
            goesOn = false
          )
        )
    }

  /** Back or Forward under `conn`, as one step of its session; success is
    * NoContent. With no session it is NoContent too: the stream is down, and
    * the session its reconnect makes takes the URL's variables
    * ([[PageWire.carriedVars]]), so the repaint shows what Back moved to. So it
    * is when the page has left `asked`, the path Back was pressed at. Refused
    * otherwise (no `conn`, a page a dashboard edit replaced:
    * [[SessionSteps.swapAnswer]]), the page reloads at its URL with a notice
    * (ADR 0024): the browser has already moved the URL, and the session's
    * choices disagree with it, so a popup Back closed would stay open.
    */
  def withSession(
      req: Request[IO],
      asked: Option[PagePath]
  )(
      f: PageActions.OnPart
  ): IO[Response[IO]] = {
    def lost(on: Option[PagePath])(why: String) =
      logger.info(
        s"Back reloaded a page${on.foldMap(p => s" at '${p.text}'")}: $why"
      ) *>
        Ok(
          Json.obj(
            PageWire.ReloadSignal -> Json.fromString(
              PageActions.BackReloadedNotice
            )
          )
        )
    req.bodyText.compile.string
      .map(PageWire.connIn)
      .flatMap {
        case None       => lost(asked)("missing conn")
        case Some(conn) =>
          sessions.get(conn).flatMap {
            case Some(session) =>
              for {
                at <- session.state.map(_.path)
                on <- asked.fold(IO.pure(Option(at)))(site.written)
                answer <- historyIn(
                  req,
                  asked.getOrElse(at),
                  s => on.contains(s.path),
                  conn,
                  lost(on.orElse(asked))
                )(f)
              } yield answer
            // The default page's rule where the post names none, so a stranger
            // is still asked to log in first.
            case None =>
              gate.handleRequirement(
                req,
                Requirement.FromSite(
                  Shown.Page(asked.getOrElse(PagePath.default))
                )
              )(NoContent())
          }
      }
  }

  private def historyIn(
      req: Request[IO],
      path: PagePath,
      there: SessionState => Boolean,
      conn: String,
      lost: String => IO[Response[IO]]
  )(
      f: PageActions.OnPart
  ): IO[Response[IO]] =
    gate.handleRequirement(req, Requirement.FromSite(Shown.Page(path)))(
      inSession(
        there,
        servedOf,
        conn,
        gone = NoContent(),
        left = NoContent(),
        lost,
        ran = NoContent(),
        page = s => s.copy(back = PageWire.backOf(req).orElse(s.back))
      )(f)
    )

  private def servedOf(part: PagePart): IO[Renderer] =
    site
      .rendererFor(part.slug)
      .flatMap(_.liftTo[IO](LiveSite.notServed(part.slug)))

  /** `f` on each part of the page, outermost first, as one step of `conn`'s
    * session, once the request is admitted. No session for `conn` is `gone`;
    * one no longer `there`, its page having gone elsewhere, is `left`; any
    * other refusal is `refuse`, with its message. `page` is what an `f` that
    * ran changes of the page itself.
    */
  private def inSession[A](
      there: SessionState => Boolean,
      served: PagePart => IO[Renderer],
      conn: String,
      gone: IO[A],
      left: IO[A],
      refuse: String => IO[A],
      ran: IO[A],
      page: SessionState => SessionState = identity
  )(
      f: PageActions.OnPart
  ): IO[A] =
    // Only the stream makes a session: a press carries too little of the page
    // to rebuild one (ADR 0024).
    sessions
      .get(conn)
      .flatMap {
        case None          => gone
        case Some(session) =>
          session
            .run(was =>
              if (!there(was)) IO.pure(Session.Step(was, Send.empty, left))
              else
                was.parts.toList
                  .traverse(part =>
                    served(part)
                      .flatMap(r => steps.checked(r, part).tupleLeft(r))
                  )
                  .flatMap { on =>
                    // Pressed on what the old renderer painted, which may have
                    // meant something else by it: repainted, not run.
                    on.collectFirstSome((r, s) =>
                      steps.swapAnswer(RendererState.Ready(r), was, s)
                    ) match
                      case Some(swap) =>
                        swap.map(
                          _.copy(answer =
                            refuse(PageActions.DashboardChangedMessage)
                          )
                        )
                      case None =>
                        PagePart
                          .inward(on)((r, s, outer) =>
                            f(on, r, s, outer)
                              .map(step => step.next -> step.send)
                          )
                          .map(done =>
                            Session.Step(
                              done.map(_._1).foldLeft(page(was))(_.put(_)),
                              done.foldMap(_._2),
                              ran
                            )
                          )
                  }
            )
            .flatten
      }
      // A 4xx becomes a refusal; a 5xx is our bug and stays with
      // [[FHError.handle]] rather than showing the user an internal message.
      .recoverWith {
        case e: FHError if e.status < 500 => refuse(e.message)
      }

  /** Answers this page alone is given have moved: one step of its session, as a
    * choice is.
    */
  def rolled(conn: String, keys: List[FetchKey]): IO[Unit] =
    inSession(
      _ => true,
      servedOf,
      conn,
      gone = IO.unit,
      left = IO.unit,
      _ => IO.unit,
      ran = IO.unit
    )((_, renderer, part, _) => steps.rolled(keys)(renderer, part))
      .handleErrorWith(e =>
        logger.error(e)("a page could not be told of its moved answers")
      )

  /** The press is answered within [[Server.SessionWindows]]' `answer`; a call
    * still running then goes on, and its failure is told to the page
    * ([[toldLate]]). A late success says nothing: the state it changed does.
    */
  private def callService(
      name: String,
      call: IO[Unit],
      req: Request[IO],
      slug: String,
      conn: Option[String]
  ): IO[StepEnd] =
    for {
      at <- IO.realTime
      renderer <- site.rendererFor(slug)
      token <- IO.unique
      node = PageActions.idParam(req, NodeParam)
      control = conn -> node
      // `None` once the press has been answered without it: whichever comes
      // first decides who reports the outcome.
      reply <- Deferred[IO, Option[Either[Throwable, Unit]]]
      stopWaiting = reply.complete(None).void
      _ <- running.update(_.updated(control, token))
      _ <- supervisor.supervise(
        call.attempt
          .map(_.some)
          .timeoutTo(windows.listen, IO.none)
          .flatMap(done =>
            for {
              newest <- running.modify(all =>
                if (all.get(control).contains(token)) (all - control, true)
                else (all, false)
              )
              inTime <- reply.complete(done)
              _ <- done match {
                case _ if inTime    => IO.unit
                case Some(Right(_)) => IO.unit
                case None           =>
                  logger.warn(
                    s"$name on '$slug' has not answered in ${windows.listen}; no longer listening"
                  )
                case Some(Left(e)) =>
                  val message = PageActions.messageOf(e)
                  logger.warn(s"$name on '$slug' failed late: $message") *>
                    conn.traverse_(
                      toldLate(
                        _,
                        slug,
                        at,
                        message,
                        // The control as it was pressed: the newest press of
                        // it, on the same build of the dashboard.
                        node.filter(_ => newest),
                        site.rendererFor(slug).map(_.exists(renderer.contains))
                      )
                    )
              }
            } yield ()
          )
      )
      answered <- reply.get
        .timeoutTo(windows.answer, stopWaiting *> reply.get)
        .onCancel(stopWaiting)
    } yield answered match {
      case Some(Right(_)) => StepEnd.done
      // Not retried: a toggle run twice is back where it started, and an
      // [[Unanswered]] one may have run.
      case Some(Left(e)) =>
        StepEnd(
          Some(PageActions.actionSignals(req, PageActions.messageOf(e), None)),
          goesOn = e.isInstanceOf[Unanswered]
        )
      case None => StepEnd(Some(PageActions.stillWorking), goesOn = true)
    }

  /** Tell the page that pressed under `conn`, wherever it has navigated since
    * and once it has reconnected. Straight to the outlet: no number covers it.
    */
  private def toldLate(
      conn: String,
      slug: String,
      at: FiniteDuration,
      message: String,
      node: Option[String],
      sameBuild: IO[Boolean]
  ): IO[Unit] =
    for {
      stream <- sessions
        .awaitStream(conn)
        .map(_.some)
        .timeoutTo(windows.linger, IO.none)
      same <- sameBuild
      shown <- stream.traverse(_.serving.get.map(_.page.slugs))
      _ <- stream.traverse_(
        _.outlet.put(
          Vector(
            Datastar.patchSignals(
              PageActions
                .lateSignals(
                  node.filter(_ => same && shown.exists(_.exists(_ == slug))),
                  message,
                  at
                )
            )
          )
        )
      )
    } yield ()

  /** Every refused action answers 200 with signals, never 4xx: the pinned
    * bundle drops a non-200 body unread (ADR 0024). The signals set the pressed
    * control's `_<node>__error`, clear the `pending` ask a choice wrote (ADR
    * 0025) and raise `_toast`. The node is the client's claim from the query
    * string; nothing is authorized off it.
    */
  def actionRefused(
      req: Request[IO],
      message: String,
      pending: Option[String] = None
  ): IO[Response[IO]] =
    Ok(PageActions.actionSignals(req, message, pending))
}

private[runtime] object PageActions {

  /** One step of a press, as the press found it. */
  enum Asked:
    case Service(call: Renderer.Pressed)
    case Choice(key: VarKey, value: Option[String], conn: String)
    case Command(command: ProviderCommand, input: Json, conn: String)

  /** How a step ended: the signals that tell the page, and whether the next one
    * runs. Only a refusal stops a press (ADR 0019): a call still running, or
    * whose answer never came, may have done what was asked.
    */
  final case class StepEnd(told: Option[Json], goesOn: Boolean)

  object StepEnd:
    val done: StepEnd = StepEnd(None, goesOn = true)

  /** What a post does to one part of its page: all of the page's, the part, and
    * what it left of the one around that.
    */
  type OnPart = (
      List[(Renderer, PagePart)],
      Renderer,
      PagePart,
      Option[PagePart]
  ) => IO[Session.PartStep[Unit]]

  val WrongSlugMessage: String =
    "connection belongs to another dashboard"

  /** A press under a `conn` this process does not hold: the page's stream is
    * down or not yet back, and only the stream rebuilds the session.
    */
  val NotConnectedMessage: String =
    "Not connected — press again once the page has reconnected"

  /** What the page reloaded by a refused Back toasts once it is back. */
  val BackReloadedNotice: String =
    "The page was reloaded to follow Back"

  /** A press on a page a dashboard edit has since replaced
    * ([[SessionSteps.swapAnswer]]).
    */
  val DashboardChangedMessage: String =
    "The dashboard changed — press again"

  val StillWorkingMessage: String =
    "Home Assistant is still working on it"

  private def messageOf(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.toString)

  /** What answers a press HA has not: no error on the control, since nothing
    * has failed.
    */
  private def stillWorking: Json =
    Json.obj(ToastSignal -> Json.fromString(StillWorkingMessage))

  /** One line of `why`: the rest is in the log, and pkl's own begins with a
    * heading.
    */
  def heldNotice(why: String): String = {
    val line = why.linesIterator
      .map(_.trim)
      .find(l => l.nonEmpty && !l.contains("Pkl Error"))
      .getOrElse("")
    "The last edit does not compile, so nothing changed. " + line.take(200)
  }

  def lateSignals(
      node: Option[String],
      message: String,
      at: FiniteDuration
  ): Map[SignalId, Json] = {
    val text = Json.fromString(message)
    (node.map(errorSignal(_) -> text).toList ++ List(
      ToastSignal -> text,
      ToastAtSignal -> Json.fromLong(at.toMillis)
    )).map((k, v) => SignalId.derived(k) -> v).toMap
  }

  private def errorSignal(node: String): String = s"_${node}__error"

  /** An untrusted id that becomes a signal name. Real ids are `[A-Za-z0-9_]`,
    * so the check is exact.
    */
  private val IdClaim = "[A-Za-z0-9_]{1,128}".r

  private def idParam(req: Request[IO], name: String): Option[String] =
    req.uri.query.params.get(name).filter(IdClaim.matches)

  /** What a command gives back, for the control that pressed: text, as a signal
    * merges an object into the one before and takes a `null` out.
    */
  def outputSignals(req: Request[IO], output: Json): Option[Json] =
    idParam(req, NodeParam).map(node =>
      Json.obj(s"_${node}__output" -> Json.fromString(output.noSpaces))
    )

  def actionSignals(
      req: Request[IO],
      message: String,
      pending: Option[String]
  ): Json = {
    val text = Json.fromString(message)
    Json.fromFields(
      idParam(req, NodeParam).map(errorSignal(_) -> text).toList ++
        pending.map(_ -> Json.fromString("")) ++
        List(ToastSignal -> text)
    )
  }

  /** `tapMod.post`'s body: the page's `conn`, whom a choice and a late failure
    * are for, and what the press posts and saw.
    */
  final case class CallBody(
      conn: Option[String],
      posted: JsonObject,
      seen: JsonObject
  )

  def callBody(body: String): Either[String, CallBody] =
    if (body.isBlank)
      Right(CallBody(None, JsonObject.empty, JsonObject.empty))
    else
      io.circe.parser
        .parse(body)
        .toOption
        .flatMap(_.asObject)
        .toRight("the call's body is not a JSON object")
        .flatMap { o =>
          def part(k: String) = o(k).fold(Right(JsonObject.empty))(
            _.asObject.toRight(s"the call's $k is not an object")
          )
          val c = Json.fromJsonObject(o).hcursor
          (part("posted"), part("seen")).mapN(
            CallBody(
              c.get[String](ConnSignal).toOption.filter(_.nonEmpty),
              _,
              _
            )
          )
        }

  /** Each posted value decoded as the source reading it declares, exactly the
    * keys the call reads: the one client input that reaches HA.
    */
  def postedValues(
      decl: CallDecl,
      posted: JsonObject
  ): Either[String, Map[String, Any]] = {
    val declared = decl.all
      .flatMap(_.all)
      .map(_.source)
      .collect { case Value.Posted(k, t) => k -> t }
      .toMap
    def as(t: ValueType, j: Json): Option[Any] = t match
      case ValueType.Int      => j.asNumber.flatMap(_.toLong)
      case ValueType.Real     => j.asNumber.map(_.toDouble)
      case ValueType.Bool     => j.asBoolean
      case ValueType.Json     => Some(j)
      case ValueType.List(of) =>
        j.asArray.flatMap(_.toList.traverse(as(of, _)))
      case _ => j.asString
    posted.keys.find(!declared.contains(_)) match
      case Some(k) =>
        Left(s"the press posted '$k', which the call does not read")
      case None =>
        declared.toList
          .sortBy(_._1)
          .traverse { (k, t) =>
            posted(k)
              .toRight(s"the press posted no '$k'")
              .flatMap(j =>
                as(t, j)
                  .toRight(s"the posted '$k' is not ${t.name}: ${j.noSpaces}")
              )
              .map(k -> _)
          }
          .map(_.toMap)
  }

  /** What a choice sets, `posted` being the press's. */
  private def chosen(
      value: Choosing,
      posted: Map[String, Any]
  ): Either[String, String] = value match
    case Choosing.Written(v)  => Right(v)
    case Choosing.Posted(key) =>
      posted
        .get(key)
        .collect { case s: String => s }
        .toRight(s"the press posted no '$key'")

  /** Why the press is refused, if the page showed a field other than it is now:
    * the fields it posts must be exactly the ones the node sees.
    */
  def seenRefusal(
      now: List[(CallField, SlotValue)],
      seen: JsonObject
  ): Option[String] = {
    val shown: Map[String, Json] =
      seen.toList.flatMap {
        case ("data", d) =>
          d.asObject.toList
            .flatMap(_.toList)
            .map((k, v) => CallField.Data(k).name -> v)
        case (k, v) => List(k -> v)
      }.toMap
    val expected = now.map((f, v) => f.name -> v).toMap
    shown.keys.toList.sorted.find(!expected.contains(_)) match
      case Some(k) => Some(s"$k: not something this control shows")
      case None    =>
        now.collectFirst {
          case (f, _) if !shown.contains(f.name) =>
            s"${f.name}: not shown"
          case (f, v) if shown(f.name) != SlotValue.json(v) =>
            s"${f.name}: ${shown(f.name).noSpaces} shown, ${SlotValue.json(v).noSpaces} now"
        }
  }

  /** A field's value as HA takes it. */
  def json(v: Any): Json = v match
    case s: String       => Json.fromString(s)
    case b: Boolean      => Json.fromBoolean(b)
    case n: Long         => Json.fromLong(n)
    case n: Int          => Json.fromInt(n)
    case d: Double       => Json.fromDoubleOrString(d)
    case xs: Iterable[?] => Json.fromValues(xs.map(json))
    case j: Json         => j
    case other           => Json.fromString(Steps.text(other))
}
