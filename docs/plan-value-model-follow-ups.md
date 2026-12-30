# Plan: what the value model left open

The open items of the slot-values stack (#657 → #667 → #658 → #666 → #669 → #670 → #672), whose
plans (`plan-slot-values.md`, `plan-one-compile.md`) are built and deleted; their decisions are
in ADRs 0028, 0034 and 0035. Nothing here is agreed yet: each item needs a design round before it
is built, and the order below is a proposal.

**State:** the small items are built (`value-model-small`); the design rounds are not started.

## Design rounds

- **An input is an `Expr`:** if `count()` and `p.history.of` answered a `slotMod.Expr`, an input
  would be an `Expr` or a literal or entity shorthand, and `wireInput` would lose its tally and
  fetch cases. With no conversion left, the wire field could take the author's name.

- **Keys derived, not written:** eight functions (`ValueExpr.key`/`inputKey`, `Value.sourceKey`/
  `key`, `Step.key`, `Lit.key`, `SortTerm.key`, `ValueExpr.inputsKey`) spell an expression as the
  string that decides whether two slots share a signal, a once-cache entry or a `valueWhile`
  decision. A field added to a case and not to its key makes two expressions share one signal, and
  nothing fails. A derived circe `Encoder` written with `noSpacesSortKeys` holds every field; the
  signal name hashes it as it hashes the key today. Every signal hash changes once (goldens), and a
  plain state read keeps its `state` name.
- **The stage copies by chimney:** `Ready.Compile` copies the wire's fields by hand (15 of them for
  `Ready.Dashboard`). A spike compiled a chimney version of the `Dashboard` and `Component` copies:
  `intoPartial` with `enableMethodAccessors` copies the fields by name, givens map nodes, slots,
  surfaces and cells (regions recurse through the node given), and
  `enableUnusedFieldPolicyCheck(FailOnIgnoredSourceVal)` failed the build listing exactly the
  fields the stage drops, so a field added on either side fails to compile. A field read inside a
  computed one must be marked unused. Chimney's string errors lose nothing: `Dashboard.compiledIn`
  already keeps only a compile failure's message. The compile can fail (`docs/experiments.md`, "A
  typed expression tree"), so the copy stays partial. One tree typed by
  its stage (`Node[E]`, GHC's trees that grow) does not fit: four leaf
  kinds change between the stages (slots, conditions, orders, call targets), so it needs a type
  parameter per kind on every node class. ADR 0035's "Two models, not one" bullet gives a reason
  against chimney that the spike answers; it is rewritten with the change.
- **One traversal per step:** `Step.about`, `parts` and `operands` are three matches over the same
  operands; one traversal gives all three. With derived keys, a new step is its case, its entry in
  that traversal, `ValueType.after`, `Steps.formatWith`, its Pkl class and its `WireShapeSuite`
  pair. `Step.label` could name the wire kind instead, which changes the messages.
- **What the type tells `validate`:** strict `Dyn` and an `Option` type, ADR 0035's open
  questions, assessed together.
- **Type variables:** a step typed over any `T` (`Count` takes `List(T)`, a `First` that keeps its
  items' type), so a list's item type could stay open until a step fixes it. `ValueType.List(of)`
  is parameterised, but every type is concrete.
- **A CEL failure as its node's error:** a card that raises is its own error now (ADR 0012). A CEL
  failure could raise too, instead of a `"cel error: …"` string carried as a value, which is the one
  way a step meets an input its type rules out (`First`, `AllOf` or `AnyOf` over a non-list). The
  whole card would go where today one line of it says what is wrong.
- **Acting on a sensor's `nan`:** a card shows the word. A dashboard that wants something else there
  (a dash, a hidden card) would match on it, as on `unavailable`.
