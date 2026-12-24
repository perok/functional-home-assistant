# ADR 0036 — Memory is a size, not a sweep

- **Status:** Accepted.
- **Date:** 2026-11-28
- **Scope:** `modules/fh-dashboard-view`, `home-addon`
- **Evidence:** `docs/experiments.md` (the classloader/collector entry and the worker entry)
  and `scripts/memory/` (the harness that produced every number here).

## Context

The add-on's memory on the Pi rose with every release and never came back down: 9 % of the box at
one point, 19.1 % (727 MiB) on 0.1.63, of which heap committed 469 MiB (used 407, tenured 285
after eight full GCs), metaspace 141, code 48, page cache 13.

Three things were measured rather than assumed.

1. **Pkl's evaluation cannot be released in process.** pkl-core's stdlib is a JVM-wide static and
   its Truffle inline caches keep the last evaluated site reachable: ~85 MiB per evaluation, up to
   three, and `Evaluator.close()` does not reach them. It is bounded — over five edits the live
   set went 50 → 136 → 204 → 301 → 55 MiB — but a build raises the server's live set by it.
2. **No collector gives the heap back on its own.** After a 120 MB build transient, 90 s idle and
   no explicit GC: committed stayed at Serial 136, G1 252, G1+periodic 252, Shenandoah 190/189
   MiB. That is why earlier work reached for `System.gc()` and the free-ratio flags: only a full
   collection returns the pages.
3. **The rest is not ours.** A boot histogram after a full GC (104 MiB live) is pkl's evaluator
   graph; our built model is a couple of megabytes. The 141 MiB of metaspace is loaded classes:
   486 of them are ours, the rest is the HTTP/effect stack, the JDK, pkl and Truffle.

## Decision

**Size the heap from the measured build peak, and do not sweep it.**

- `-Xmx` is chosen from the peak live set of a real build on the deployment's own workspace. On
  the reference house, 320M survives five edits and 256M dies on the second; the bundled default
  stays 512M because a bigger house needs the headroom, and `max_heap` remains the knob. DOCS
  states what the number decides and how to read it from `/system/diagnostics`.
- **No `System.gc()` and no `MinHeapFreeRatio`/`MaxHeapFreeRatio`/`-ShrinkHeapInSteps`.** They
  existed to undo a grown heap; a heap that is not allowed to grow past what a build needs has
  nothing to undo. `-Xms` stays small (64M), so the resting figure is the cap, not a reservation.
- **SerialGC.** It had the smallest footprint of the five configurations measured and the same
  pause order as the others at this heap size; Shenandoah's 0.2 ms pauses cost ~40 MiB of RSS and
  buy nothing against a build that takes seconds.
- **`-XX:TrimNativeHeapInterval=30000`.** glibc keeps what native code freed: ~200 MiB of RSS that
  NMT cannot see, and the trim took the settled figure from 703 to 622 MiB on the reference house.
  It is a periodic *native* trim, not a collection: no safepoint, and 0.44–1.34 ms per run at
  ~350 MiB of native heap (the 70–200 ms `jcmd System.trim_native_heap` shows is the attach
  handshake, not the trim).
- **The site's JSON is rendered without indentation** (`wireRenderer`). Pkl keeps the text of its
  last evaluations, and 87 % of a real site's 6.1 M characters were indentation, at two bytes each
  since one of them is outside Latin-1. On the reference house, two boots each: settled RSS 560 and
  544 MiB with it, 474 and 468 without; peak 584 and 610 against 530 and 525.
  That is after a boot: edits still grow the heap to its cap, so what they gain is a lower cap. Five
  edits now survive 256M, where the indented text runs out of memory on the second; 224M does not.
- **No second JVM for evaluation.** A per-edit child and a keep-alive worker were both built and
  measured; both move the pin into the child instead of removing it. The worker was +279 MiB
  through an edit and roughly half the speed for 60 MiB at idle, so it was deleted rather than kept
  behind a flag.
- **The pkl floor is accepted and stated.** It is 104 MiB of live set at boot and 59–65 MiB once
  the caches have gone megamorphic; it is reported as its own line whenever memory is measured, not
  hidden inside "the add-on".

## What was measured (reference house, RSS MiB, full GC before each reading)

| heap cap | boot | after five edits | settled |
|---|---|---|---|
| 512M (the shipped default) | 640 | 916 | 916 |
| 384M | 604 | 744 | 754 |
| 320M | 616 | 703 | 703 |
| 256M | 598 | **OOM on the second edit** | — |
| **320M + the native trim** | **621** | **660 peak** | **622** |

The live set after a full collection is 59–65 MiB at every cap — the heap's *committed* size, not
the live data, is what the figure reports, which is why the cap is the lever. On the Pi,
`max_heap: 384M` moved the supervisor's figure from 19.1 % to 14.0 % (727 → 575 MiB), with tenured
at 157 MiB on a cache-warm boot and 285 after a build.

## Consequences

- The reported figure becomes a constant: the heap cap plus ~250 MiB of JVM overhead plus the pkl
  floor. On the reference house at a 320M cap with the trim, boot 621, build peak 660, settled 622
  MiB — flat, with no forced collection.
- On the Pi, `max_heap: 384M` took 19.1 % to 14.0 % (727 → 575 MiB) with no code change.
- Below that, the remaining terms are architectural, not tunable: the class footprint is
  dependency-bound (cats/fs2/http4s ≈ 29 MiB of metadata, JDK ≈ 20, pkl+Truffle ≈ 16, ours ≈ 7),
  and the heap floor is pkl's evaluation plus the served model. A native image is the only single
  change that deletes the metadata, and it is a project with its own costs (no
  `jcmd`/NMT/JFR/heap dumps on the target; pkl interpreted).
- `/system/diagnostics` carries what this decision needs: the process's own RSS split, the whole
  `memory.stat`, `memory.peak`, `memory.events`, and `unaccounted` (`current − anon − file`), so the
  next rise is placed from the Pi instead of inferred on a laptop.

## Rejected, with numbers

- **A disposable classloader for pkl** — a bare `polyglot.Engine.create()` pins its own loader
  before any guest code runs, with no pkl and no languages on it; the retention is bounded anyway.
- **G1 and Shenandoah as the fix** — no collector uncommits by itself; measured above.
- **A child JVM per edit (#710) and a keep-alive worker** — latency and total footprint,
  measured above.
- **`System.gc()` after every build (#471)** — it works, and it is a stop-the-world on every edit
  to undo a heap size that should not have been reached.

## Revisit if

- The evaluator stops pinning in process (then the floor moves and the question changes).
- A collector gains true idle uncommit, which would replace the sizing trade.
- The class footprint becomes the target: then it is a native-image or dependency-stack decision,
  and the deciding measurement is a headless native-image build of the pkl evaluation, timed
  against the same workspace.
