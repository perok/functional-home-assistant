# Plan: simplify the card library

Stacked on #964. One PR per step, with this plan as the first commit (`docs/plan-simplify-library.md`).

**The check for every step:** all suites, the HTML goldens and the pictures. Steps 2–5, 8 and 9 must leave both byte-identical. Step 6 may change signal names in the goldens of hue sliders only. Site build time is measured before and after steps 2–6.

**State (2026-12-29):** 1–4 built (#965–#968), 6 built (#969, #971), 7 built (#972), 10 built, 9 done for the four core files. 5 and 8 wait for an answer below.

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

## 5. A shared base for cards that are a row: tried, proposed to drop
- Built on the tile and the slider, it rendered the same and saved 6 lines of code (58 added, 64 removed), for a `row.` prefix throughout both cards and a switch in `ActiveNode`.

## 6. Two small steps in Scala: an element of a list, and rounding
- The hue slider then needs no CEL, and the second CEL version of level, percent and fill goes.
- With it, a test that every compiled expression answers its declared type.
- `percentExpr`, `valueExpr`, `minExpr` and `maxExpr` go. The one test that used them takes the percentage as a named input.

## 7. A runtime error stays in its card (new behaviour)
- Found with step 6: a sensor reporting `nan` stopped its page from opening. No step throws on what an entity reports now, and a CEL failure already shows its message in its card, so what is left is a bug of our own.
- The card says "Could not show this card", with the error under it to open; the log says it too, and the rest of the page goes on.
- In our own tests a contained error still fails the suite, so bugs stay loud.

## 8. The typed expression tree: read through, proposed to drop
- What would go is about 25 lines: the CEL iterator passed through `Evaluator.build`, `read` and `step`, and `compile` beside `compiled`. A typed copy of every source and step that holds an expression is at least as many. An estimate from the code, not a spike.
- The compile could still fail: a posted value read outside a call is found there, not by the types.
- The drift it would guard against is held by `StepsSuite`, which runs every chain of three steps against its type.

## 9. Comments
- Four core files first (`slot`, `node`, `tap`, `predicate`), then the rest. Keep what an author needs and what would cause a mistake if deleted.

## 10. Close the old plans
- `docs/plan-after-regions.md` is deleted; `docs/plan-value-model-follow-ups.md` loses what is built.

## Not in this plan
- Translations (#100), press and hold, weather and camera (#329).

## Your call
- Step 5: drop it?
- Step 8: drop it? Typing all 11,049 expressions of a real site takes 2–3 ms, and picking a comparison when the site is built saves 3–4 ns each time it runs.
- The render cache: remove it? On a real site 2,048 of 2,147 live values are signals, which never use it. The other 99 are inside more-info popups, so it helps only when two browsers have the same popup open. Then it saves about 4 µs of rendering per changed card for ten viewers.
- A sensor that reports `nan`: show the sensor's own word, as for `unavailable`, instead of a blank?
