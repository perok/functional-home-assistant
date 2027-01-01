# Plan: a provider is declared, and the engine knows none by name

Today `Provider`, `FetchRequest`, `EditorFetch`, `EditorCommand` and `ProviderCommand` are closed enums in
`fh-ha`, so the Home Assistant library names the editor's commands. `Providers` has a field per provider,
`Server` takes `editor` in three signatures, and who may ask is checked in three places. This reverses
ADR 0031's "a provider is a case in a closed sum".

## Principles

They go to the top of ADR 0031 when this is built.

1. **Declared apart from running.** What a provider offers is a plain value, read by the build, the tests and
   the server with nothing started.
2. **The engine knows no provider by name.** A new one is one Scala object, its Pkl module and a line in the list.
3. **A provider knows its questions and its data**, never pages, sessions, cards or who asked.
4. **All an instance holds is in its one `Resource`.** When it starts and ends is in the declaration, and its end
   takes everything with it, its address too.
5. **A fetch gets and can be asked again at any time; a command does, once, at a press.**
6. **An answer says how long it holds**, a failed one too.
7. **Every question is written down and checked at the build.** A viewer's value only picks among them.
8. **Who may ask is declared with the provider and checked in one place.**

Live state is no provider: Home Assistant pushes every entity's, and each render reads it from the
store's index (`StateStore`), where a provider is asked a question and answers later.

## The shape

```scala
trait Provider[Needs, A] {
  def name: String
  def access: Access
  def lives: Lives
  def start(needs: Needs, host: Host): Resource[IO, A]

  def fetches: List[Fetch[A]] = Nil
  def commands: List[Command[A]] = Nil
  def serves: Option[A => WebSocketBuilder2[IO] => HttpRoutes[IO]] = None
}

enum Lives {
  case WithServer                         // one for everyone: server start to server stop
  case WithSession(idle: FiniteDuration)  // one each: first question, until idle and shown by no card
}
```

A fetch and a command are a name and a function of the running `A`, with typed input; the engine does the JSON.
`host.address` is where what it serves is found.

| Module | Holds |
|---|---|
| `fh-ha` | the shape, since an expression can read an answer, and `HistoryProvider`, of Home Assistant's recorder |
| `fh-dashboard-view` | the engine: lifetimes, access, mounts, the check of a dashboard against the list |
| `fh-server` | `EditorProvider`, and the list |

## Steps, a PR each

1. **Declared providers and their list.** The editor's names leave `fh-ha`; `Server` takes the list; access is
   checked once; `Mounts` mounts what has `serves`. `BuildApp` is given the list too. A draft's preview gets only
   the `WithServer` ones, or it would open a draft of the draft. One test reflects over the Pkl modules and
   compares their fetches and commands with the declared ones. The suites of `fh-dashboard-view` that name the
   editor use a small provider of their own.
2. **A fetch is provider, name and input**, with the choice around the whole input. History's cases go from
   `FetchTemplate`, `FetchRequest`, `Validate` and `Renderer.refusedAt`; its rule on periods goes into
   `HistoryProvider`. An answer is read by the type its fetch declares, in place of `Series.celPoints` everywhere
   (issue #1047). Authors write what they wrote. Benched before and after: a question is a key in every render.
3. **An answer says how long it holds**: `Until` a time, `While` a wait goes on, or `Always`. The keys and the ticks
   leave the providers for the engine. A failed answer holds for `SharedCache.FailureTtl`: without a time of its
   own its key would never be told of again. Every key due at one instant is still told of at once.

## Not now

Loading providers from jars at run time; a provider whose data is pushed (issue #774).
