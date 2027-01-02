# Plan: tidy the server

Seven steps, a PR each, stacked in this order. No behaviour changes in any of them: the goldens, the
oracle suites and the touched benches are what shows it.

1. **The runtime's folders depend one way** (`runtime-layers`): `decide` ← `render` ← `session` ←
   `http`. What sits in the wrong one moves to where it is used first: what a page was sent
   (`PagePart`, `Reached`, `Painter`) to `decide`, its head and the escaping to `render`, the
   protocol's names (`PageWire`) to `session`. A test holds the direction.
2. **The site's life has a home**: reload, dump refresh, and the registry and source watches leave
   `ServerApp`, which then only wires.
3. **No default hides a forgotten part**: a production constructor names its logger and its minifier.
4. **smithy4s goes**: one REST call and one data type, as http4s and circe, which are there already.
5. **`RenderBench` is cut**: split by topic, and benches of answered questions are deleted.
6. **The editor page's state**: what `app.ts` holds in loose variables goes into small objects, each
   changed only through its own functions.
7. **`Renderer` is split**, then `Server`: what a state means, whether a viewer's choice is allowed,
   and HTML; then routes, streams, and who gets which provider instance.

The last PR deletes this file.
