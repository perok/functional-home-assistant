# Known issues in the vendored Datastar

Bugs we work around. Check each on an upgrade.

## A patch with `useViewTransition` is overtaken by the event after it

Events are dispatched in order, but this one only *schedules* its DOM change; the docs say
nothing about order. True of the bundle here (v1.0.4), and of
`library/src/plugins/watchers/patchElements.ts` on `main` as read on 2026-12-22, when v1.0.5
was the latest release:

```js
target.startViewTransition(() => onPatchElements(ctx, args))   // the result is ignored
```

The browser runs that callback only once it has captured the old page, at its next frame
([spec](https://drafts.csswg.org/css-view-transitions-1/): "called asynchronously, once the
current state of the document is captured"; queueing other DOM changes is "best left to a
feature or framework"). Until then Datastar goes on applying events, to the old DOM, and the
late patch then overwrites them with older HTML and `data-signals` seeds. Measured on a
40-slider page: 4–13 ms, 56–76 ms with the CPU slowed 6x.

It bites when the two patches touch the same elements. Ours always do: a navigation's landing
replaces the root. A state change right behind it was lost, signal and element both.

- **Our workaround**: `behind` in `src/js/shell.ts` holds `datastar-patch-*` events after such
  a patch until `fhLanded`. It assumes only a landing uses `useViewTransition`.
- **Is it fixed?** Upgrade the bundle and run `DatastarMorphContractSuite`: "a patch overtakes
  the view-transition patch before it" asserts the bug, so it FAILS once Datastar waits. Then
  delete `behind` and its release in `fhLanded`, that test and this section; `NavigateSmokeSuite`'s "a change right behind
  the landing" must pass without them.
- **Reporting it** (not done; no such issue was found on 2026-12-22). Title: "A patch with
  useViewTransition is applied after the events that follow it". Reproduce by sending these in
  one write to a page holding `<div id="t">start</div>`:

  ```
  event: datastar-patch-elements
  data: useViewTransition true
  data: elements <div id="t">first</div>

  event: datastar-patch-elements
  data: elements <div id="t">second</div>
  ```

  Expected `second`; the page ends on `first`. Without `useViewTransition` it ends on
  `second`. Suggested fix: queue later patches until the transition's `updateCallbackDone`
  settles, which also happens when the transition is skipped.
