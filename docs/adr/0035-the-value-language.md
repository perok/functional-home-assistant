# ADR 0035 — The value language: one evaluator, typed reads, one absent value

A `ValueExpr` is an s-expression written as a pipeline: `source |> f |> g` is `(g (f source))`,
Clojure's `->`. `state |> Compare(eq, 21)` is `(compare = (state x) 21)`, and `List[a, b] |>
AllOf` is `(and a b)`. Every reading in a dashboard is one — a slot, a condition (a clause, a
guard, a pick's `by`, `c.iff`), an order term, a CEL source's named input — and **one
evaluator** runs them all (`fh.view.runtime.decide.Evaluator`), so a reading means the same thing
wherever it stands.

Because it is an s-expression, the literature on small expression languages applies as is and is
the first place to look before inventing a rule: the evaluator is SICP §4.1.7's `analyze`,
absence is SQL's `NULL` and Clojure's `nil`, and a comparison picks its meaning by type as CEL's
checker picks an overload.

## Values

Text, raw text, whole, real, bool, list, entity, series, JSON, and `null`, the one absent value.

**Conversion is a step, except at the slot.** Where a value meets its slot, text, a number, a
bool and `dyn` become text (ADR 0034); nowhere else does anything convert, so each step names the
types it takes, and answers a value of the type it says (`StepsSuite` runs every chain of three). A fetch's series becomes JSON through `json` and text through `jsonText`, or raw
text (SVG) through `chart` (ADR 0031). Each conversion is a step of one fixed type rather than one
step with a mode, so a type never depends on an option: JSON for a raw hole will be `jsonRaw`.

**Reads are typed.** A state is text; an attribute is the JSON's own value (`Long`, `Double`,
`String`, `Boolean`, a list, a map), never its printed text, so `attr(x)` reads `21` on a card and
in a condition alike (`Steps.read`). A typed read of one attribute converts only that one
until something has built the entity's whole attribute map (`EntityState.attribute`).

**A list source declares its item type** (`itemType`, `bool` for the and/or of conditions), and each
item is held to it. The type is the list's own, never read off its items or the step after it, so an
empty list is typed as any other. Its size is the runtime's: `AllOf` over none holds, `AnyOf` over none does not, `Count` is 0, `IndexOfTrue` is no value. `IndexOfTrue`
is the position of the first item that holds, stopping there: an item with no value does not hold
and the chain goes on, so a clause reading an attribute its entity does not report falls to the next
(ADR 0003, a set's member is picked by it).

**A node variable's value is text** (`Value.Var`, ADR 0033): the viewer's, so a reading of one is
decided per viewer, where every other source is decided once per state version.

**A fixed list or object is JSON as the dashboard wrote it** (`Value.Json`): a colour's numbers, or
the buttons of a notification. Only a call's data takes one, since no slot can show it. Nothing in it
is read live; a field that must be is a value of its own, one level up.

**A posted value is its declared type** (`Value.Posted(key, type)`, ADR 0023): what one press
posted under `key`, decoded as `type` (`int`, `real`, `bool`, `text`, or a list of one) before
anything reads it, so a value of another type refuses the press. It is not `Var`: a variable is
held per viewer across requests and read by any slot, while a posted value lives for one request
and only its call reads one: the build compiles a call in the one scope that may read it, so a
posted value anywhere else fails the build.

**A `Check` step keeps a value to a test.** Its steps run over the incoming value and must end in
a bool (`Compare`, `Match` or CEL; the build refuses any other end). While they come out `true`
the value passes through unchanged, and otherwise the result is `null`, which is what a posted
value out of range needs: a slot's `default` fills it, and a call's field with no value refuses
the press, naming the field. Its type is its input's. Two bounds are two checks in a row. The
slider checks its drag to the range its track draws, and the wheel its `[h, s]`, so a page
cannot send HA a value its own control could not. The test reads the value again where the
step before it is read (a `Run` takes no value in), so a check follows cheap reads.

**`null` comes from two places only.** An entity read: an entity the store lacks, an attribute the
entity does not report, a JSON `null`. And a step with no result: `First` over an empty list,
`Element` past the end of a list, `Number`, `Round`, `Percent`, `Fill` and `Duration` over text that is
not a finite number (a sensor may report `nan`), a failed `Check`, CEL returning
`null`. A `once`
read is of *which entity this is* (a service picked by its domain), which it is whether or not
the store holds it, so it reads the entity's identity and never gives `null`.

**HA's no-value states, `unavailable` and `unknown`, are text, not `null`.** HA keeps them as
states and tests them with `has_value()`, and the library matches them as text (`activeOf`'s off
arms, the tap's refusal). Steps get the read as it is. They are one named set,
`EntityState.unavailableStates`, which two boundaries read: the bypass and an order key. A sensor's
`nan` or `inf` is in it: the sensor saying it has no reading, so a card shows that word, as HA does.

## Strictness: the implicit `Option`

**Every step is strict** in its input and its operands: over `null` it does not run, and gives
`null` (a Postgres `STRICT` function; Clojure's `some->`). That is the lift to `Option` — every
reading is, in effect, an `Option`, and the compiler is its `map` — kept implicit: an entity can
leave HA at any time, so every read would be an `Option` and the type would tell `validate`
nothing; and at runtime it is one `null` check per step with no allocation (an `Option` per
operand showed in `RenderBench` on the slider path).

**Three constructs see `null`, SQL's three:**

- `Match`: `null` is a value no case names, so it takes `otherwise` (`CASE x WHEN … ELSE`).
- and/or: Kleene's logic, as SQL's — `false` decides an and, `true` an or, else `null`. `Not` is
  strict (`NOT NULL` is `NULL`).
- A reading's `default`: at its end, `null` becomes the default (`COALESCE`, Clojure's `or`). It is
  the one way to lift `null` to a value. A mid-pipeline form (an `OrElse` step) waits for a card
  that needs one.

`WithUnit`'s unit operand is optional by its spelling, the one operand that is not strict.

A step does not guess a value for its card: `Percent` and `Fill` over what they cannot read give
`null`, and the `percent`/`fill` builders (`core/simple.pkl`) set `0 %` and `100%` as the
reading's `default`, so the card says what it looks like empty.

**CEL is strict too.** A `null` value never reaches a CEL step, since CEL over a whole entity that
is not there only errors. What is absent *inside* a value, an attribute, CEL's own machinery
handles (`has`, `? :`, optionals). A CEL source's named inputs reach it as CEL's `null`, and a
bool-typed input is the condition decided. A CEL result that is an optional
(`value.attr[?'u']`) is lifted at the step's boundary — `optional.none()` to `null`,
`optional.of(v)` to `v` — so the next step sees a value or `null`, never a wrapper.

## Comparison

In Pkl a comparison of a state or an attribute is one class, `predicate.pkl`'s `Cmp`:
`door.state.eq("open")`, and `c.state.eq("open")`, which is also what a set's member answers
`q.eq(q.stateProp, "open")` with. Equal conditions are equal values, so an `and` or an `or` drops a
repeat however each was written.

`Compare` takes its meaning from the operand's type; only an attribute (`dyn`) waits for its
runtime value:

- **a number literal** compares on the number line, `eq` included, so `21` and `21.0` are equal
  (CEL's heterogeneous numeric equality, Scheme's `=`). A text side is parsed, and one that is not
  a number fails `eq` and every ordering, as HA's `numeric_state` ("`unavailable` doesn't pass");
  `ne` is `!eq`, as in CEL, where values of two types are unequal;
- **a text literal** compares as text, ordering numeric when both sides parse, else false;
- **a bool literal** is equality;
- **between two reads**, two numbers use the number line, anything else the text rule.

No other coercion: silent coercion is JS's `==`, where `"0" == 0` and `0 == ""` but `"0" != ""`.
Lisp names the comparison (`=` numeric, `string=` text); here the literal's type names it, so the
wire carries nothing extra. An order key compares by the same rule (`Evaluator.Keys`).

## Where a value leaves the language

Each boundary converts once:

- a **text slot** shows the value printed; with nothing to show, `null` or `""`, its `default`,
  else `""`;
- a **bool slot** shows `true` only for `true`; `null` or anything else shows its `default`, else
  `false`;
- a **condition** holds only on `true`, as SQL's `WHERE`;
- an **order key** sorts `null`, `""` and a no-value state last in either direction;
- a **CEL input** is CEL's `null`.

## The bypass

An entity read reads as is: the state's text, the word included, and its attributes as HA reports
them. `bypassUnavailable` is the one exception, and it makes sense in one place: a **text slot's
own source, reading an entity's state or the whole entity**. There a no-value state shows the
word and no step runs (`CASE WHEN state IN (…) THEN state ELSE <the reading> END`). It defaults
to `false`, how a read behaves everywhere else; the wire omits the default; `validate` refuses it
anywhere else (`ValueExpr.bypassError`) — an operand, a guard, a list item, a condition, an
order key, a CEL input, an attribute read, a bool slot. The library opts in on the builders that
show a state as text (`valueSlot`, the secondary line, the slider's readout).

An input type is not an output type: `x.state.eq("off")` compares the state's text and
produces a bool, and over `unavailable` that comparison is meaningful (false), so it runs. The
trap this closes: with the bypass on by default, a bool slot from that condition got the string
`unavailable`, which a Mustache section and `attr:` take as true — `{{#off}}` rendered `OFF` on an
unavailable switch.

## The evaluator

- **One compiler, run once, at the build**: a reading compiles to a closure (SICP's `analyze`: the
  tree is walked once, never per call). Validation walks the wire model into a second, compiled
  one, every expression beside its run, and everything that runs reads only that — so nothing can
  reach an expression with no run. An expression inside another compiles into its parent's run.
- **Two models, not one**: a class holding an expression has a compiled twin. One model
  parametrised by its expression type needs a cast between stages, and compiling in the decoder
  would make a decoder fail on what is not a decoding error.
- **Early stops are picked at compile time**: a count stops once its comparison is settled, an
  and/or at the item that decides it, `First` in one pass with no sorted list.
- **One implementation per step**, matched exhaustively, so a step the evaluator does not run fails
  to compile.
- **What wakes a reading is what its reads name** — the source's entities, the operands', those an
  order term names; no step adds any. A set's candidate list names its candidates; a set of areas
  names only what its guards name.
- **Closures, not a bytecode VM or a class per reading**: a reading is a few steps whose work lives
  in shared helpers, so faster dispatch would shorten only the gaps (2–4% of a render;
  `docs/experiments.md`).
- **CEL is allowed wherever a value is read**, a bool where a bool is required; the library still
  writes simple steps, and CEL in a guard costs about three times the allocation. A CEL that fails
  reads as not holding.

## Open questions: what the type should tell `validate`

- **Strict `dyn`.** An attribute read and a CEL result are `dyn`, which fits a text and a bool slot
  alike, so a list attribute on a text slot reaches the wall rather than failing the build. Strict,
  `dyn` would fit no slot without a conversion; attribute types from the dump would spare most.
- **An `Option` type.** Absence stays implicit. CEL already types an optional read; a checked lift
  would let `validate` say "this can be empty and nothing says what to show" — but since any entity
  can leave HA, every entity read would be optional unless absence stays outside the type. To be
  decided when a card needs it.

## Considered and rejected

- **Two evaluators, a condition interpreter beside the slot pipeline.** They disagreed: an
  attribute read `21.0` (its JSON text) in one and `21` in the other, an absent entity made a
  comparison false in one and read `""` in the other, and each skipped a step the other ran.
  Refusing the shapes where they differ would have kept both.
- **A stand-in state for an absent entity** (an empty `EntityState`). One absence had three
  spellings; a stand-in is Common Lisp's `NIL`, false, empty and absent at once, so `gethash`
  needs a second return value to tell them apart.
- **An error field per slot** for a reading whose entity has gone. An entity goes missing when HA
  drops it, and the dump refresh then rejects the new dump (`DumpRefresh.Rejected`, naming the
  dashboard), which is where to show it.
- **A type for a set's ids**, so `First` could tell ids from text. It would be a special case of
  its own; what wakes a reading is already decided by its reads.
