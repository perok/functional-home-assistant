# ADR 0022 — An id carries what kind of thing it names

- **Status:** Accepted
- **Date:** 2026-08-18
- **Scope:** `model/Ids.scala` and every runtime signature that takes an id
- **Refines:** ADR 0012 (a patch target is a leaf's own element). ADR 0003 owns candidate sets;
  this owns how their ids are typed.

## Context

Every id in the runtime is a string, and they all read alike — a node, a set's container, a member,
a DOM target, a signal name. The failures from mixing them share a signature: **they are silent, and
they are permanent.** A DOM id stored where a node id belongs names a fragment that can never be
rendered again, so the node stops updating for the session's life. A container id taken from the
static index instead of the member graph — an inner set is not in the static index — gives right ids,
right markup and **no patch ever**. A member's root read the same way patches every viewer whether
or not they are shown its case. All three were real, found by accident, and invisible in the code.

## The decision

**An id's type says what kind of node it names, and the compiler enforces it at every consumer.**
Opaque types over `String`: `NodeId` (an addressable node, minted by the one tree walk), `SetId <:
NodeId` (a candidate set's container at any depth), `MemberId <: NodeId` (a materialised member),
`DomId` (what a patch targets) and `SignalId` (a signal store name). Inside one renderer a node is
also its index position, which `holds` and the render cache key by; what crosses a dashboard swap is
the `NodeId`.

Three rules make it work:

- **Derivation is one-way and narrow**: a `NodeId` becomes a `DomId` and nothing travels back.
- **`<: String`, deliberately**: an id IS a string for interpolation and prefix tests; what the bound
  forbids is a bare string, or a `DomId`, where a `NodeId` is expected.
- **Narrowing is a PARSE, at one place**: the only way to turn an id from elsewhere into a `SetId`
  is the member graph's lookup, whose answer is the proof.

**Every consumer is protected**: a signature taking a `SetId` cannot be satisfied from the static
index, so the zero-patches failure is unreachable by accident. **The mint is a guardrail, not a
proof**: minting asks for the set it names as evidence, but that value can be fabricated (tests do,
deliberately); closing it fully would fold minting into the member graph, worth doing only if a
wrong mint ever happens.

## Rejected

- **A flat enum over the kinds** — loses `<: String`, so every use needs unwrapping for the same
  errors.
- **Typing `DomId`/`SignalId` further** — already separate, with no second kind of either.
- **A narrower key on the parse map** — its readers arrive with an arbitrary id asking whether it is
  a set AT ALL.
- **A validation helper instead of types** — the shape the bugs already had: a check each caller must
  remember. Parse, don't validate.
