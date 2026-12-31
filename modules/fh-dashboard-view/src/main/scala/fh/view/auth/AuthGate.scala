package fh.view.auth

import api.homeassistant.ws.domain.HaUser
import cats.effect.IO
import cats.syntax.all.*
import fh.view.model.{Access, Admits, Role, Shown}
import com.comcast.ip4s.Ipv4Address
import fs2.Stream
import org.http4s.headers.{Authorization, Location}
import org.http4s.{
  AuthScheme,
  Credentials,
  HttpRoutes,
  Request,
  Response,
  Status,
  Uri
}

/** What a request must satisfy (issue #89). No `Open` case: a public route
  * simply does not go through the gate. How a refusal is shaped (login redirect
  * or plain status) is the route's choice via `onInvalid`, since a redirected
  * SSE stream or action POST fails unreadably.
  */
enum Requirement derives CanEqual:

  case FromSite(shown: Shown)

  /** For a surface no dashboard owns; the same `Access.permits` decides both.
    */
  case FromAccess(access: Access)

object Requirement:

  val Admin: Requirement = Requirement.FromAccess(Access.Admin)

/** Each route declares its requirement where it is written (issue #89).
  * `accessOf` reads the live registry, so a reload that changes access applies
  * on the next request; an unknown slug answers `Access.default`, so probing
  * for dashboards needs a login.
  *
  * Open only so `TestAuth.openGate` can override [[of]].
  */
open class AuthGate(
    sessions: AuthSessions,
    identifyToken: String => IO[HaUser],
    accessOf: Shown => IO[Admits],
    // The default trusts nobody, so saying nothing about ingress grants none.
    ingressUsers: IngressUsers = _ => IO.pure(None),
    trustedProxy: Option[Ipv4Address] = None
) {

  /** This gate, asking the same of every page. */
  def only(access: Access): AuthGate =
    new AuthGate(
      sessions,
      identifyToken,
      _ => IO.pure(access),
      ingressUsers,
      trustedProxy
    )

  def sessionOf(req: Request[IO]): IO[Option[String]] =
    AuthSessions
      .cookieOf(req)
      .flatTraverse(id => sessions.get(id).map(_.as(id)))

  /** Ingress first: HA has already logged the user in. Then the cookie (the
    * direct port), then a bearer token (a machine).
    */
  def of(req: Request[IO]): IO[Option[HaUser]] =
    ingressUser(req).flatMap {
      case some @ Some(_) => IO.pure(some)
      case None           =>
        session(req).flatMap {
          case Some(s) => IO.pure(Some(s.user))
          case None    => bearerUser(req)
        }
    }

  def roleOf(req: Request[IO]): IO[Role] = of(req).map(Role.of)

  /** [[roleOf]], and again as it changes under a login. */
  def roles(req: Request[IO]): Stream[IO, Role] =
    Stream
      .eval(watchable(req))
      .flatMap(
        _.fold(Stream.eval(roleOf(req)))(id =>
          sessions.watch(Some(id), Role.of)
        )
      )

  private def ingressUser(req: Request[IO]): IO[Option[HaUser]] =
    trustedProxy
      .flatMap(Ingress.userIdOf(req, _))
      .fold(IO.pure(None))(ingressUsers)

  def handleRequirement(
      req: Request[IO],
      requirement: Requirement,
      onInvalid: (Status, String) => Response[IO] = AuthGate.saySo
  )(
      handler: IO[Response[IO]]
  ): IO[Response[IO]] =
    (accessFor(requirement), of(req)).flatMapN { (access, user) =>
      if (access.permits(user)) handler
      else IO.pure(onInvalid.tupled(denial(access, user)))
    }

  private def accessFor(requirement: Requirement): IO[Admits] =
    requirement match {
      case Requirement.FromAccess(access) => IO.pure(access)
      case Requirement.FromSite(shown)    => accessOf(shown)
    }

  /** 401 and 403 apart: only the first is worth a login page. */
  private def denial(
      access: Admits,
      user: Option[HaUser]
  ): (Status, String) =
    user.fold(Status.Unauthorized -> "Not logged in.") { _ =>
      Status.Forbidden ->
        (if (access.rules.contains(Access.Admin))
           "This needs a Home Assistant admin."
         else "You do not have access to this dashboard.")
    }

  /** The handler gets "does the rule still hold" over the same `permits` the
    * door used, and decides itself how to say goodbye (`Server.untilRevoked`).
    */
  def handleStream(
      req: Request[IO],
      shown: Shown,
      onInvalid: (Status, String) => Response[IO] = AuthGate.saySo
  )(
      handler: Stream[IO, Boolean] => IO[Response[IO]]
  ): IO[Response[IO]] =
    streamAccess(req, shown).flatMap(
      _.fold(d => IO.pure(onInvalid.tupled(d)), handler)
    )

  /** [[handleStream]]'s decision without a response: a stream that moves to
    * another page asks it again for that one.
    */
  def streamAccess(
      req: Request[IO],
      shown: Shown
  ): IO[Either[(Status, String), Stream[IO, Boolean]]] =
    (accessOf(shown), of(req)).flatMapN { (access, user) =>
      if (!access.permits(user)) IO.pure(Left(denial(access, user)))
      else revocationOf(req, access).map(Right(_))
    }

  /** Only a cookie session can be revoked. Watching the store for an ingress or
    * bearer request answers false on the first element, and behind ingress that
    * was an endless `_reload` loop. Ingress wins over a stale cookie, as in
    * [[of]].
    *
    * `Stream.never`, not `emit(true)`: `untilRevoked` halts when either side
    * ends.
    */
  private def revocationOf(
      req: Request[IO],
      access: Admits
  ): IO[Stream[IO, Boolean]] =
    watchable(req).map(
      _.fold(Stream.never[IO])(id => sessions.watch(Some(id), access.permits))
    )

  private def watchable(req: Request[IO]): IO[Option[String]] =
    ingressUser(req).flatMap(_.fold(sessionOf(req))(_ => IO.none))

  private def session(req: Request[IO]): IO[Option[AuthSession]] =
    AuthSessions.cookieOf(req).flatTraverse(sessions.get)

  /** Resolved against HA like a login, so `fh` needs no secret of its own. A
    * rejected token is just anonymous.
    */
  private def bearerUser(req: Request[IO]): IO[Option[HaUser]] =
    req.headers.get[Authorization] match {
      case Some(Authorization(Credentials.Token(scheme, token)))
          if scheme == AuthScheme.Bearer =>
        identifyToken(token).attempt.map(_.toOption)
      case _ => IO.pure(None)
    }

}

object AuthGate {

  val saySo: (Status, String) => Response[IO] =
    (status, message) => Response[IO](status).withEntity(message)

  /** For page loads only; a 403 is not redirected, or a logged-in user loops.
    */
  def orLogIn(req: Request[IO]): (Status, String) => Response[IO] =
    (status, message) =>
      if (status == Status.Unauthorized)
        Response[IO](Status.SeeOther)
          .putHeaders(Location(loginRedirect(req.uri)))
      else saySo(status, message)

  /** A route added to the group later inherits the rule. */
  def require(gate: AuthGate, requirement: Requirement)(
      pf: PartialFunction[Request[IO], IO[Response[IO]]]
  ): HttpRoutes[IO] =
    // Off the PartialFunction, not built `HttpRoutes`: matching must not run
    // the handler, or an unauthorised `PUT /edit/file` writes before the no.
    HttpRoutes.of[IO] {
      case req if pf.isDefinedAt(req) =>
        gate.handleRequirement(req, requirement)(pf(req))
    }

  def loginRedirect(target: Uri): Uri =
    Uri(path = Uri.Path.Root / "auth" / "login")
      .withQueryParam("next", nextOf(target))

  /** A path, never a full URI, so `next` cannot be an open redirect. */
  def nextOf(target: Uri): String = {
    val p = target.path.renderString
    val q = target.query.renderString
    val path = if (p.isEmpty) "/" else p
    if (q.isEmpty) path else s"$path?$q"
  }

  /** Backslashes and control characters are refused anywhere: a browser turns
    * `/\host` and `/<tab>/host` into `//host`. Capped because it rides in the
    * login cookie ([[LoginTickets]]), which a browser drops past 4 KiB.
    */
  def safeNext(raw: Option[String]): String =
    raw
      .filter(s =>
        s.startsWith("/") && !s.startsWith("//") && !s.contains(":") &&
          !s.exists(c => c == '\\' || c.isControl) &&
          s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MaxNext
      )
      .getOrElse("/")

  // Base64 grows it by a third, which leaves the cookie room for the rest.
  private val MaxNext = 2048
}
