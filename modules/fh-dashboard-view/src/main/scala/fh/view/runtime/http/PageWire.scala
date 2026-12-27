package fh.view.runtime.http

import cats.data.NonEmptyList
import cats.effect.IO
import fh.view.runtime.decide.VarKey
import fh.view.runtime.render.{
  Addressed,
  Datastar,
  PageHead,
  Patch,
  Patches,
  Renderer,
  SseFrame
}
import fh.view.runtime.session.{PagePart, Reached}
import fh.view.model.SignalId
import io.circe.{Decoder, Json}
import org.http4s.*
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets.UTF_8

/** What a page and its server tell each other: the signals' names, what a
  * request carries of the page's state ([[cursorOf]], [[connOf]],
  * [[carriedVars]]), and the signal frames that keep the page's copy current.
  * The page's side is `datastar.ts` and `shell.ts`.
  */
private[runtime] object PageWire {

  /** What a document hands back on its first connect, as query params on the
    * `data-init` URL: **the first connect carries no view state** (`data-init`
    * fires from `<body>` before descendants' `data-signals` merge), so a
    * signals-only read renders the default tab. Signals win on a reconnect.
    */
  case class Restore(
      conn: String,
      // Without it the first connect repaints the body the document holds.
      cursor: Option[Cursor] = None
  ) {

    /** `&amp;`: this lands in an HTML attribute. */
    def query: String = {
      val params = cursor.toList.flatMap(c =>
        List(
          s"${cursorParam(ReloadHashSignal)}=${encode(c.reloadHash)}",
          s"${cursorParam(PatchHashSignal)}=${encode(c.patchHash)}"
        ) ++ c.sends.zipWithIndex.flatMap((send, place) =>
          List(
            s"${cursorParam(partField(place, SendSignal))}=${send.store}",
            s"${cursorParam(partField(place, OwnSignal))}=${send.own}"
          )
        )
      ) :+ s"$ConnSignal=${encode(conn)}"
      params.mkString("?", "&amp;", "")
    }

    private def encode(s: String): String =
      java.net.URLEncoder.encode(s, UTF_8)
  }

  /** The committed values a reconnect carries for this build's declarations,
    * looked up by exact name: a declarer id may itself contain `__`, so the
    * signal name cannot be parsed back. An empty one is no value, not a choice.
    * Untrusted; the caller checks them.
    */
  def carriedVars(
      req: Request[IO],
      renderer: Renderer
  ): Map[VarKey, String] =
    signalsOf(req).fold(Map.empty) { c =>
      val page = pageCommitted(req, renderer)
      val committed = page.filter(_._2.nonEmpty)
      // A history variable is read from the URL, as a load reads it: after Back
      // the URL leads the committed value, whose commit may have been lost with
      // the stream (OracleSuite: Press, Drop, Back, Forget). Any other only
      // where the page holds none, a navigation's target.
      c.get[String](QuerySignal)
        .toOption
        .fold(committed) { q =>
          val fromUrl =
            renderer.vars.inUrl
              .filter(k => renderer.vars.inHistory(k) || !page.contains(k))
          committed.filterNot((k, _) => fromUrl(k)) ++
            varChoicesOf(q).view
              .filterKeys(fromUrl)
        }
    }

  /** Each declared variable's committed value as the page holds it, `''` for
    * none ([[VarGraph.committed]]).
    */
  def pageCommitted(
      req: Request[IO],
      renderer: Renderer
  ): Map[VarKey, String] =
    signalsOf(req).fold(Map.empty) { c =>
      renderer.vars.defaults.keys.toList.flatMap { key =>
        c.downField(key.committedSignal).as[String].toOption.map(key -> _)
      }.toMap
    }

  /** Where the page opened each variable a URL mirror compares to
    * ([[VarKey.initialValueSignal]]), which the SSE GET carries.
    */
  def carriedInitials(
      req: Request[IO],
      renderer: Renderer
  ): Map[VarKey, String] =
    signalsOf(req).fold(Map.empty) { c =>
      renderer.vars.mirroredInitials.toList.flatMap { key =>
        c.downField(key.initialValueSignal)
          .as[String]
          .toOption
          .filter(_.nonEmpty)
          .map(key -> _)
      }.toMap
    }

  /** Untrusted and not narrowed; the caller narrows to declarations. */
  def varChoicesOf(req: Request[IO]): Map[VarKey, String] =
    varChoicesOf(req.uri.query)

  def varChoicesOf(query: String): Map[VarKey, String] =
    varChoicesOf(Query.unsafeFromString(query.stripPrefix("?")))

  private def varChoicesOf(query: Query): Map[VarKey, String] =
    query.params.toList
      .flatMap((k, v) => VarKey.fromParam(k).map(_ -> v))
      .toMap

  /** Echoed in every action POST body so it finds its stream. Minted and seeded
    * by the document.
    */
  val ConnSignal: SignalId = SignalId.derived("conn")

  /** What an action says about itself: the pressed control, written into the
    * action's URL when the page is rendered ([[Renderer]]'s `?node=`).
    */
  val NodeParam: String = "node"

  val ToastSignal: String = "_toast"

  /** When the press `_toast` reports was made, in epoch milliseconds: set for a
    * failure told late, whose reader has moved on, so the page names the time
    * (in its own zone) and keeps the message until it is tapped.
    */
  val ToastAtSignal: String = "_toastAt"

  /** `_`-prefixed so the default filter keeps the cursor out of every request
    * but the SSE GET, which includes it back ([[SseInclude]]). Nested because
    * Datastar merges nested objects, so a live batch can patch only `send`.
    */
  val CursorSignal: SignalId = SignalId.derived("_cursor")

  val HaDownSignal: SignalId = SignalId.derived("_haDown")

  /** When the copy this document is was stored, as text for the banner; empty
    * in one the server answered. `sw.ts` fills it in and sets [[SseSignal]] to
    * 1, finding both as [[PageShell.pageInto]] writes them; the stream's first
    * patch clears it.
    */
  val StoredAtSignal: SignalId = SignalId.derived("_storedAt")

  /** The page's URL query, which `datastar.ts` keeps current ([[carriedVars]]).
    */
  val QuerySignal: SignalId = SignalId.derived("_query")

  /** A Back's token (`datastar.ts`): its post sends it as [[BackHeader]], and a
    * reconnect carries it.
    */
  val BackAskSignal: SignalId = SignalId.derived("_backAsk")

  /** The Back the server last answered: its history commit echoes the post's
    * token, and an opening the reconnect's, which answers a Back whose post was
    * lost, beside the last one committed, whose commit may have found no stream
    * (space-separated). Until then the page writes nothing to its history (ADR
    * 0005).
    */
  val BackSignal: SignalId = SignalId.derived("_back")

  val BackHeader: CIString = CIString("Fh-Back")

  /** The [[PathSignal]] a Back was asked under, on its post: the page may have
    * gone to another dashboard before it arrives, which its `conn` does not
    * tell.
    */
  val PathHeader: CIString = CIString("Fh-Path")

  /** The page's path, `d/<slug>` or `` for the default dashboard: what Back
    * compares the URL to, and what a session this process forgot opens.
    */
  val PathSignal: SignalId = SignalId.derived("_path")

  /** A navigate's pending ask: the path a press asked for (`core/tap.pkl`'s
    * `navAsk`), until the landing clears it, as a tab's pending choice (ADR
    * 0025). Not in [[SseInclude]]: a reconnect does not carry an ask.
    */
  val PathAskSignal: SignalId = SignalId.derived("_path__pending")

  /** Where this page can navigate to by repaint: the dashboards whose head's
    * unpatchable part is its own, by path. Read by `fhNavigate`, so a click
    * knows without a round trip; [[Server.swap]] checks again.
    */
  val NavSignal: SignalId = SignalId.derived("_nav")

  /** The page's path as `_path` names it. */
  def pathOf(req: Request[IO]): String =
    req.pathInfo.renderString.stripPrefix("/")

  /** The stream's state as the client sees it: 0 fine, 1 retrying, 2 gave up.
    * The offline banners (`theme.pkl`) and the slider and wheel read it.
    */
  val SseSignal: String = "_sse"

  /** Re-dispatched by `shell.ts` for the SSE stream's own fetch. Shared with
    * the TypeScript: rename one and the banner silently stops updating.
    */
  val StreamEvent: String = "fh-stream"

  /** The resume fields under [[CursorSignal]] (ADR 0011). A mismatched
    * `reloadHash` reloads and `patchHash` patches the head, the page's one; and
    * under each part's place (`p0`), `send` and `own`, the store's and the
    * part's numbers its last send applied ended with, decide what that part is
    * owed ([[Opening.ofPage]]).
    */
  val ReloadHashSignal: String = "reloadHash"

  val PatchHashSignal: String = "patchHash"

  val SendSignal: String = "send"

  val OwnSignal: String = "own"

  private def partKey(place: Int): String = s"p$place"

  def partField(place: Int, field: String): String =
    s"${partKey(place)}.$field"

  val PrevConnParam: String = "prev"

  val ReloadSignal: SignalId = SignalId.derived("_reload")

  val reloadPatch: SseFrame =
    Datastar.patchSignals(Map(ReloadSignal -> Json.True))

  /** What a reconnecting browser claims its DOM holds. `sends` by
    * [[PagePart.place]].
    */
  case class Cursor(
      reloadHash: String,
      patchHash: String,
      sends: List[Reached]
  ) {
    def sendOf(place: Int): Option[Reached] = sends.lift(place)
  }

  /** One shape, not a lookup per field: a partial payload is a `Left` that
    * [[cursorAnomaly]] reports, rather than a silent fall-through to the
    * document's frozen params.
    */
  private val cursorDecoder: Decoder[Cursor] = {
    val reached = Decoder.forProduct2(SendSignal, OwnSignal)(Reached(_, _))
    Decoder.instance { c =>
      def sends(place: Int): Decoder.Result[List[Reached]] = {
        val part = c.downField(partKey(place))
        // The outermost is always there; the first absent one ends the list.
        if (place > 0 && !part.succeeded) Right(Nil)
        else
          for {
            send <- part.as(using reached)
            rest <- sends(place + 1)
          } yield send :: rest
      }
      for {
        reloadHash <- c.get[String](ReloadHashSignal)
        patchHash <- c.get[String](PatchHashSignal)
        all <- sends(0)
      } yield Cursor(reloadHash, patchHash, all)
    }
  }

  /** A cursor that does not decode (a filter that dropped one of its fields, an
    * old page): the only symptom is a resume quietly larger than it should be,
    * forever. One dropped whole falls back to the document's params, which this
    * cannot see.
    */
  def cursorAnomaly(req: Request[IO]): Option[String] =
    signalsOf(req)
      .map(_.downField(CursorSignal))
      .filter(_.succeeded)
      .flatMap(_.as(using cursorDecoder).left.toOption)
      .map(f =>
        "reconnect carried a cursor that does not decode " +
          s"(${f.getMessage}) — resuming from the document's frozen params " +
          "instead. Check the client's filterSignals: every cursor signal " +
          "must reach the SSE GET."
      )

  /** Signals first: the `data-init` params are frozen at page render, and
    * preferring them resumes from the original version forever.
    */
  def cursorOf(req: Request[IO]): Option[Cursor] =
    signalsOf(req)
      .flatMap(_.downField(CursorSignal).as(using cursorDecoder).toOption)
      .orElse(cursorFromQuery(req))

  /** The hashes alone are still a cursor: a page open across an upgrade that
    * changed the numbers' shape repaints, and its head has to be compared.
    */
  private def cursorFromQuery(req: Request[IO]): Option[Cursor] = {
    val p = req.uri.query.params
    def number(place: Int, field: String) =
      p.get(cursorParam(partField(place, field))).flatMap(_.toLongOption)
    def sends(place: Int): List[Reached] =
      (number(place, SendSignal), number(place, OwnSignal)) match
        case (Some(send), Some(own)) =>
          Reached(send, own) :: sends(place + 1)
        case _ => Nil
    for {
      hash <- p.get(cursorParam(ReloadHashSignal))
      patchHash <- p.get(cursorParam(PatchHashSignal))
    } yield Cursor(hash, patchHash, sends(0))
  }

  def cursorParam(field: String): String =
    s"$CursorSignal.$field"

  /** Signals first, as in [[cursorOf]]. */
  def connOf(req: Request[IO]): Option[String] =
    signalsOf(req)
      .flatMap(_.get[String](ConnSignal).toOption)
      .orElse(req.uri.query.params.get(ConnSignal))
      .filter(_.nonEmpty)

  /** [[PathHeader]]; none on a post a script made. */
  def pathOfPost(req: Request[IO]): Option[String] =
    req.headers.get(PathHeader).map(_.head.value)

  /** A Back's post's token ([[BackHeader]]). */
  def backOf(req: Request[IO]): Option[String] =
    req.headers.get(BackHeader).map(_.head.value)

  /** The page's last Back token, which a reconnect carries. */
  def backAskOf(req: Request[IO]): String =
    signalsOf(req)
      .flatMap(_.get[String](BackAskSignal).toOption)
      .getOrElse("")

  def signalsOf(req: Request[IO]): Option[io.circe.ACursor] =
    req.uri.query.params
      .get("datastar")
      .flatMap(io.circe.parser.parse(_).toOption)
      .map(_.hcursor)

  /** Sent on connect and on a swap, where the hashes can change; live batches
    * send [[cursorPatch]] alone.
    */
  private def cursorValues(
      head: PageHead,
      parts: NonEmptyList[PagePart]
  ): Map[SignalId, Json] =
    Map(
      CursorSignal -> Json.fromFields(
        List(
          ReloadHashSignal -> Json.fromString(head.reloadHash),
          PatchHashSignal -> Json.fromString(head.patchHash)
        ) ++ parts.toList.map(sentField)
      )
    )

  private def sentField(part: PagePart): (String, Json) =
    partKey(part.place) -> Json.obj(
      SendSignal -> Json.fromLong(part.sent.store),
      OwnSignal -> Json.fromLong(part.sent.own)
    )

  def cursorSignals(
      head: PageHead,
      parts: NonEmptyList[PagePart]
  ): SseFrame =
    Datastar.patchSignals(cursorValues(head, parts))

  /** Every variable of the page with the value this viewer has of it. */
  def committed(
      page: NonEmptyList[(Renderer, PagePart)]
  ): Map[VarKey, String] =
    page.toList.flatMap((r, s) => r.vars.committed(s.values)).toMap

  /** A connect's last event: the cursor plus what only the server may assert
    * (ADR 0025) — HA's health, and the node variables, total so a choice this
    * session does not hold resets to the declared value — and every ask ended,
    * the Backs' in `backs` included ([[BackSignal]]). What a connect does not
    * commit never will: a dead stream leaves an ask standing, and its commit is
    * in this event or was lost with a forgotten session.
    */
  def openingSignals(
      page: NonEmptyList[(Renderer, PagePart)],
      haDown: Boolean,
      backs: List[String] = Nil
  ): SseFrame = {
    val values = committed(page)
    Datastar.patchSignals(
      cursorValues(PageHead(page.map(_._1)), page.map(_._2)) ++
        Map(
          HaDownSignal -> Json.fromBoolean(haDown),
          BackSignal -> Json.fromString(backs.distinct.mkString(" ").trim)
        ) ++
        VarKey.committedSignals(values) ++
        values.keys.map(k => k.pendingSignal -> Json.fromString(""))
    )
  }

  /** The numbers of the parts a pull sent something to. A patch, so
    * [[Patches.encode]] can merge it into the batch's own signal frame.
    */
  def cursorPatch(sent: List[PagePart]): Option[Patch] =
    Option.when(sent.nonEmpty)(Patch.Signals(Map(cursorJson(sent))))

  private def cursorJson(sent: List[PagePart]): (SignalId, Json) =
    CursorSignal -> Json.fromFields(sent.map(sentField))

  /** A variable change's send: its patches, then the commit, which carries the
    * send's number when it patched, last so an echo of it says the panel
    * applied.
    */
  def commitFrames(
      patches: List[Addressed],
      part: PagePart,
      committed: Map[VarKey, String],
      answer: Map[SignalId, Json]
  ): List[SseFrame] = {
    val last = VarKey.committedSignals(committed) ++
      Option.when(patches.nonEmpty)(cursorJson(List(part))) ++ answer
    Patches.encode(patches) ++
      Option.when(last.nonEmpty)(Datastar.patchSignals(last))
  }

  /** The tab's previous session, from `sessionStorage` (per tab, unlike a
    * cookie). A retirement notice, never an identity to adopt, so two tabs
    * never share a session.
    */
  def prevConnOf(req: Request[IO]): Option[String] =
    req.uri.query.params.get(PrevConnParam).filter(_.nonEmpty)

  /** Everything a reconnect tells the server; anything not named here is
    * invisible to it. The default exclude is neutralised (`(?!)`) because
    * include and exclude are ANDed.
    *
    * '''Declared before [[SseRetry]], which reads it''': a forward `val`
    * reference reads `null`. That shipped as `include:'null'`, and no reconnect
    * carried a cursor, `conn` or choice. [[cursorAnomaly]] cannot see it (an
    * empty store looks like a first connect); `ServerRoutesSuite` asserts the
    * served page.
    *
    * A committed node variable rides it, its pending ask does not: a session
    * this process forgot adopts the choices from it and from the URL's query
    * ([[carriedVars]]).
    */
  val SseInclude: String =
    s"^($ConnSignal$$|$QuerySignal$$|$BackAskSignal$$|$PathSignal$$|$CursorSignal\\.|${VarKey.SignalPrefix}(?!.*__pending$$))"

  /** `always`: the pinned bundle's default retries a dropped connection but not
    * a completed 200, and this stream should never end.
    *
    * The bundle counts retries over the page's whole life, successful
    * reconnects between them included, so its default of 10 would strand a wall
    * tablet at its 11th drop. At the longest wait (30 s) this many last three
    * days.
    */
  val SseRetry: String =
    s"{retry:'always',retryMaxCount:10000,filterSignals:{include:'$SseInclude',exclude:'(?!)'}}"
}
