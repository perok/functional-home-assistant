# Plan: simplify the card library

Stacked on #964. One PR per step, with this plan as the first commit (`docs/plan-simplify-library.md`).

**The check for every step:** all suites, the HTML goldens and the pictures. Steps 2–5, 8 and 9 must leave both byte-identical. Step 6 may change signal names in the goldens of hue sliders only. Site build time is measured before and after steps 2–6.

## 1. Bug found on the way: device classes that don't match Home Assistant
- Ours say `co` and `co2`; HA says `carbon_monoxide` and `carbon_dioxide`. `glass_break` is missing.
- Today such a sensor loses its device class, so a CO alarm reads "on"/"off", not "detected"/"clear".

## 2. One way to write a reading and a condition
- `door.state.eq("on")` and `q.entity(door).stateIs("on")` both stay, but build the same object underneath.
- `{ entityId = … }` by hand in the wheel, bar, gauge and progress cards becomes `e.state`, `e.attrs.x` or `c.exprOf(e, …)`.
- `Reading` keeps one field for what it reads, `source`. The constructors fill it.
- An axis (`l.brightness`) and a list of options (`l.effects`) each offer their current value as a reading. The raw `Cmp` in `select.pkl` goes.

## 3. `select.pkl`
- Two small classes, one over a variable and one over an entity, each naming its cards outright. No names built from strings, no `startsWith`.

## 4. The slider: one axis as a part
- A part with no look of its own: an axis' range, position, percent, readout and the call it posts.
- The slider's row and `c.stepper` both use it. Today the stepper builds a whole slider to read these.
- Switching between brightness, temperature and colour moves out of `EntitySlider` into its own class.

## 5. A shared base for cards that are a row
- Label, icon, value, second line, `disabled`, `end` and `bottom`, declared once for the tile and the slider; the button takes the ones it has.
- Try it on the tile and the slider first. Stop and show you if it does not end in less code.

## 6. Two small steps in Scala: an element of a list, and rounding
- The hue slider then needs no CEL, and the second CEL version of level, percent and fill goes.
- With it, a test that every compiled expression answers its declared type.
- `percentExpr`, `valueExpr`, `minExpr` and `maxExpr` go. The one test that uses them changes to a named input.

## 7. A runtime error stays in its card (new behaviour)
- The card says it could not be shown, the log says why, and the rest of the page goes on.
- In our own tests a contained error still fails the suite, so bugs stay loud.

## 8. The typed expression tree (look first, then decide)
- Typing an expression would answer a tree: each node's type, its CEL and program, what it reads. The compile then lowers that tree and cannot fail.
- Spike it on `ValueExpr` and `Evaluator`, and count what goes: the second typing of nested expressions, the CEL iterator, the walks that repeat each other.
- Show you the numbers before it is built. Stop if it is not clearly less code, or if a render gets slower.

## 9. Comments
- Four core files first (`slot`, `node`, `tap`, `predicate`), then the rest. Keep what an author needs and what would cause a mistake if deleted.

## 10. Close the old plans
- Delete `docs/plan-after-regions.md` (all built).
- Cut `docs/plan-value-model-follow-ups.md` to what is still open: strict `Dyn`, and what the typed tree leaves.

## Not in this plan
- Dropping the render cache: it already gives one render per changed card (ADR 0012), and this item leaves the old plan.
- Translations (#100), press and hold, weather and camera (#329).

## Your call
- Step 6: is it fine to remove `percentExpr` and friends, and change that one test?
- Step 7: is "Could not show this card" the right text?
