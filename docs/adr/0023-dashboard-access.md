# ADR 0023 — Home Assistant is the identity provider; access is a per-dashboard rule

- **Status:** Accepted
- **Date:** 2026-08-20
- **Scope:** `fh/view/auth/`, the routes, the access rule in the Pkl library
- **Uses:** ADR 0021's entrypoint — this is the site-wide setting it reserved `site.pkl` for.

## Context

Every route was unauthenticated, safe only while the server bound loopback; remote access makes
that a wish. The instance already has a user database with roles, and it is not ours: Home
Assistant's. A second one would mean a second password, a second admin flag to keep in step, and a
worse login screen than HA's (which has MFA).

The distinction that is easy to get wrong: **this is a new, browser-side notion of user.** The
server↔HA feed is unchanged — one machine token, one shared connection. What is added is *who is
looking at the page*, and, for a tap, *who is acting*.

## The decision

### HA is the identity provider

**Login is HA's own OAuth2 + IndieAuth**, verified live: a LAN `client_id` works with no public
reachability (the redirect shares its host, so HA never fetches it), a dead refresh token is
distinguishable from an unreachable HA, and `auth/current_user` is the whole identity and role
source. No add-on and no crypto library.

**A tap acts as the person.** HA attributes a `call_service` to whoever owns the connection, so a
tap on the shared feed would be the add-on's. A tap is instead a REST call carrying the user's own
short-lived access token. Behind ingress there is no user token to act with, so ingress taps stay
the add-on's.

**The cookie is an opaque handle; the state lives server-side.** A random id, `HttpOnly`,
`SameSite=Lax`, 90 days. The server keeps `id → {user, refresh, access, clientId, verifiedAt}` in a
registry deliberately SEPARATE from the runtime's sessions: that one is a TAB, this one a PERSON,
and merging two facts into one shape fakes one with the other. No token reaches the browser, so a
stolen cookie is a session, not an HA credential. The `client_id` is stored because HA accepts a
refresh only under the exact string the login sent, and that string differs by route (IP,
hostname, ingress prefix). `SameSite=Lax` is the CSRF control for the action POSTs, `Lax` because
the OAuth callback is a cross-site top-level GET.

The registry is written through to a file (`0600`) to survive restarts; a file that exists but does
not decode refuses to boot with the recovery named — signing the household out silently would read
as somebody else's problem.

**The flow has two addresses.** The authorize redirect is built from where a BROWSER reaches HA;
the token exchange, refreshes and the identity check are dialled where THIS PROCESS reaches HA.
Under the add-on the latter is not the supervisor proxy either: the proxy serves no `/auth/…` and
authenticates its websocket as the add-on, rejecting a user's token. The rule to check the next
such wiring against: **anything holding somebody else's credential bypasses the supervisor; only
the machine-token feed goes through it.** Each address is ranked from what each source actually
knows (an explicit setting, HA's own `internal_url`, the socket already held, then a guess).

### Who is admitted

**The requirement is declared where the route is**, not in a central table: a route that knows its
own slug says so instead of being guessed at. A whole surface with one rule (the editor: admin) is
wrapped once, so a route added later inherits it — decided on whether a request MATCHES, before the
handler runs, so an unauthorised write never happens. There is no "open" requirement: a public
route simply goes through no gate.

**One predicate admits both a route and a dashboard**: the editor being admin-only and a dashboard
authored `access = c.access.admin` are the same rule evaluated the same way.

**The rule is authored data**: `public`, `authenticated`, `admin`, or `users(…)` — named from the
dump's users (ADR 0013), so a misspelt name fails the build — per dashboard on `entry.pkl`, with a
site default on `site.pkl`. `public` is what a wall tablet needs. `users` is literal: an admin not
listed is refused. Precedence is resolved once, at build, so the validated dashboard carries its
rule.

**Every part of a page must let the viewer in** (`Admission`): the site's own island and each on the
path, for the page and its stream. Not "the strictest rule": `admin` and `users(…)` have no order. A
part that sets no rule adds none, and one that sets a rule asks it of everything inside it. The site's
is a default and not such a rule: it is asked where no island on the path sets one, so an island can
be public in a house that is not, with the bars round it (`LiveSite.rulesOf`).

**A call is its island's, wherever that is shown**: `sse/call/bedroom/<id>` is admitted to whoever may
open one of the pages the island is on. So a bar of the site's, which is on every page, is nobody's to
press from outside on a site with no public page. Plain bars for a viewer an outer part's own rule
refuses could be added; today they are refused the page.

**A rule is also a condition**: `c.iff(c.access.admin)`, or `c.access.users(…)` in any place a condition
goes. It is the same rule with the same answer, asked of who is looking, which the session sets from the
user the gate reads as a page variable (ADR 0033). So there is one vocabulary for who someone is, and no role
beside it. As a condition it hides and does not protect. A press is admitted by its
island and not by whether its card was shown, so what acts for admins stands on an island for admins.
Refusing the press of a card hidden from its viewer was left out: it would be a second rule about
access, on a card, beside the one on the island. A role that changes repaints an open page, at once
for a login and behind ingress when its stream next connects. It does not reload it: logging out of a
public page would, and the device would keep a new copy of it (ADR 0014).

**Admission is not a one-time event.** A stream runs for hours, so it is interrupted by the *same*
predicate the door used: logging out, revocation in HA or losing a role reaches an open dashboard.
A revoked stream says goodbye with the page's reload signal, so the tab is sent to login rather
than left showing the house. Only a cookie session can be withdrawn, so only a cookie-admitted
stream watches the store (watching for an ingress or bearer request looped the page forever).
The rule itself moves too: when the `access` of any part of an open page changes, or its path no
longer names the same islands, it reloads and meets the gate again (`LiveSite.moved`). A page that
reconnects to a stream it is refused is told to reload as well, not left retrying.

**Revalidation is one background sweep**: a session older than HA's access-token life is refreshed
and its role re-read. ANY answer from HA other than a refreshed token ends the session — a bug of
ours is indistinguishable from a revoked grant, and loud beats silently carrying a dead session —
while an unreachable HA ends nothing. The sweep runs at boot too, so nothing stale is used after
downtime, and no request ever waits on HA.

**A login in flight is held by the browser**: the OAuth `state` names a short-lived signed cookie
the callback requires, which binds a callback to the browser that started it (a callback link
handed to someone else signs in nobody). A session is one browser's; logging out ends only it.

**Behind ingress there is nobody left to log in.** HA has authenticated the user, and the
Supervisor forwards who they are in headers it strips from incoming requests. The header is worth
nothing on its own — the direct port is the same 8080 — so the boundary is **where the connection
came from**: the Supervisor's fixed address, which HA's add-on docs make a requirement. The role is
resolved against HA's account list (cached five minutes), and an id it cannot place is nobody.

**Machines carry the same identity**: the `fh` script sends an HA long-lived token as a bearer,
resolved as a login is (cached, lookups bounded so junk tokens cannot turn requests into sockets).
The credential lives in its own file, apart from the machine configuration.

**The packages under `/system/pkl/` are admin-only too**: the dump names the whole house and its
users. pkl fetches them itself, so the token reaches it as a request header the workspace's
`.fh/base.pkl` declares (ADR 0010), matched against the instance's own URL so it goes nowhere else.

**A refusal's shape follows who is asking.** Only a page load redirects a `401` to login (a `403`
does not: the person is past login); everything a page opens was already admitted, so a later
refusal means the session died and reads as an error.

### What an admitted viewer may do

**A tap may make only a call its own dashboard declares.** The access rule says WHO; this says
WHAT, and without it admission to the most permissive dashboard would be admission to every service
on every entity. A tap names a **declared call** by id — a hash of its declaration (service,
target, data, each a value expression) — and the server refuses an id the dashboard does not
declare or the pressed node does not place. A call is one kind: an HA service, this viewer's
choice of a node variable (ADR 0033), or a sequence of those (ADR 0019).

**The server runs its own evaluation of the call** at the press. The page sends only:

- `posted`, the values the card supplies (a drag's position), each decoded as its declared type —
  the one client input that reaches HA;
- `seen`, what the page last knew of each call field that reads live state, which must equal what
  the server computes now, or the press is refused naming the field. A service the state picks (a
  lock's) is such a field: a press that races a change the page has not shown is refused rather
  than acting on what the screen did not show (ADR 0016).

No call field reads a node variable: the press is answered as a decision, with no viewer.

The target is exact. An area or floor call is expanded by HA when it runs, so it reaches what HA
puts there, including later additions — bounded by the declaration. A call over a query set sends
the candidates present at the press, from the server's own store, so it never reaches an entity the
build did not name; an `exclude` is decided the same way. Not built yet: a per-user allow or deny
list on what an area call may reach.

**A viewer's value cannot make a fetch read another entity**: a fetch's entity is written down at
build, and a variable only picks among its listed windows. The set a dashboard may read
(`referencedEntities`) is deliberately narrower than the set it subscribes to (`watchedEntities`,
ADR 0030), which also walks what merely decides; neither may be merged into the other.

**The slug is supplied, not authored**, since a module does not know its own: `{{dashboardSlug}}` in a
card's template, which is every call's URL. A dashboard is validated under the slug it is served as,
so a `--slug` rename cannot leave a compiled tap posting elsewhere.

## Rejected

- **A minted UUID as `client_id`** — not a legal IndieAuth client id; a UUID path would work and
  fill HA's revocation list with URLs nobody can attribute.
- **A stateless encrypted cookie carrying the tokens** — a credential in the browser, revocable only
  by a key rotation that logs everyone out, and an open stream cannot receive a new cookie.
- **A client-triggered refresh ping** — the server already knows.
- **A central classifier over every path** — it guessed a route's slug, and guessed wrong.
- **A test-only "auth off" mode** — a gate disabled in every test is a gate nothing tests.

## Consequences

- Under ingress nobody logs in twice; the login flow is for the direct port. Both end at the same
  user and role.
- Dashboards require a login by default.
- The session and credential files hold HA tokens inside a workspace users keep in git — gitignored
  and `0600`, and their location is issue #165.
- A refused action says less over REST (a bare `400` where the WebSocket named the field).
- The browser-facing HA address is resolved once at startup, which is wrong for a remote browser
  (HA's `external_url`); deferred with remote access.
