# ADR 0036 — Memory is a size, not a sweep

- **Status:** Accepted.
- **Date:** 2026-11-28
- **Scope:** `modules/fh-pkl`, `modules/fh-server`, `home-addon`
- **Evidence:** `docs/experiments.md` (the classloader/collector entry and the worker entry)
  and `scripts/memory/` (the harness that produced every number here).

## Context

The add-on's memory on the Pi rose with every release and never came back down: 9 % of the box at
one point, 19.1 % (727 MiB) on 0.1.63, of which heap committed 469 MiB (used 407, tenured 285
after eight full GCs), metaspace 141, code 48, page cache 13.

Three things were measured rather than assumed.

1. **Pkl's standard library keeps the sites it evaluated.** It is a JVM-wide static, and each call
   site in it that takes a function (`List.map`, `toMap`, `mapIndexed`, …) remembers the last three
   functions it was given. A function leads to the class it calls into, and that to the whole
   evaluated site. `Evaluator.close()` does not reach them. Over five evaluations of the reference
   house the live set went 101 → 188 → 254 → 48 → 33 MiB: a fourth function makes a call site stop
   remembering, for good.
2. **No collector gives the heap back on its own.** After a 120 MB build transient, 90 s idle and
   no explicit GC: committed stayed at Serial 136, G1 252, G1+periodic 252, Shenandoah 190/189
   MiB. That is why earlier work reached for `System.gc()` and the free-ratio flags: only a full
   collection returns the pages.
3. **The rest is not ours.** Our built model is a couple of megabytes. The 141 MiB of metaspace is
   loaded classes: 486 of them are ours, the rest is the HTTP/effect stack, the JDK, pkl and Truffle.

## Decision

**Keep no evaluation, size the heap from the measured build peak, and do not sweep it.**

- **The call sites are filled before the first evaluation** (`PklBuild.unpinned`): `unpin.pkl` calls
  every `pkl:base` method that takes a function, and is evaluated four times, each bringing new
  functions. It is a workaround for something only pkl can fix, chosen over the alternatives in
  `docs/experiments.md` ("Other ways to stop pkl keeping a site"). It costs no measurable time: 0.57 s
  before the first evaluation, which is then as much faster, since the classes are loaded; a boot
  answered by the eval cache does not run it. After it the live set is 28 MiB after every evaluation.
  It covers `pkl:base` only: `pkl:syntax`, which parses Pkl source, keeps a site the same way, and a
  dashboard has no use for it.
  `PklUnpinnedSuite` holds both halves: that a finished evaluation is garbage, and, by reflection
  over `pkl:base`, that a pkl upgrade has not added a method the module misses.
- `-Xmx` is chosen from the peak live set of a real build on the deployment's own workspace. On
  the reference house, 224M survives five edits; the bundled default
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
- **The site's JSON is rendered without indentation** (`wireRenderer`). The whole text is on the
  heap at a build's peak, and 87 % of a real site's 6.1 M characters were indentation, at two bytes each
  since one of them is outside Latin-1. On the reference house, two boots each: settled RSS 560 and
  544 MiB with it, 474 and 468 without; peak 584 and 610 against 530 and 525.
- **No second JVM for evaluation.** A per-edit child and a keep-alive worker were both built and
  measured. The worker was +279 MiB through an edit and roughly half the speed for 60 MiB at idle, so
  it was deleted rather than kept behind a flag.

## What was measured (reference house, 2026-12-24, RSS MiB, boot with empty caches and five edits)

| heap cap | unpinned | boot | after five edits | full GCs |
|---|---|---|---|---|
| 384M | no | 595 | 675 | 21 |
| 320M | no | 574 | **out of memory on the third edit** | 190 |
| 384M | yes | 576 | 678 | 8 |
| 256M | yes | 520 | 550 | 13 |
| **224M** | **yes** | **488** | **518** | 16 |

The live set at the end is 52–59 MiB in every run that finishes. The committed heap grows to its cap
either way, so unpinning alone does not lower the figure: it is what lets the cap come down. Of what
the add-on uses at 224M, more than half is outside the heap.

## Consequences

- The reported figure is the heap cap plus about 300 MiB of JVM.
- A cap that is too low shows as full collections before it shows as an error: the Pi at 384M,
  without this, had spent 19 s in 17 of them by the end of its boot.
- Below that, the remaining terms are architectural, not tunable: the class footprint is
  dependency-bound (cats/fs2/http4s ≈ 29 MiB of metadata, JDK ≈ 20, pkl+Truffle ≈ 16, ours ≈ 7),
  and the heap's peak is one evaluation plus the served model. A native image is the only single
  change that deletes the metadata, and it is a project with its own costs (no
  `jcmd`/NMT/JFR/heap dumps on the target; pkl interpreted).
- `/system/diagnostics` carries what this decision needs: the process's own RSS split, the whole
  `memory.stat`, `memory.peak`, `memory.events`, and `unaccounted` (`current − anon − file`), so the
  next rise is placed from the Pi instead of inferred on a laptop.

## Rejected, with numbers

- **A disposable classloader for pkl** — a bare `polyglot.Engine.create()` pins its own loader
  before any guest code runs, with no pkl and no languages on it.
- **pkl's native binary once per build** — the server fits in less, but each build is a second
  process of ~445 MB that takes no heap limit.
- **G1 and Shenandoah as the fix** — no collector uncommits by itself; measured above.
- **A child JVM per edit (#710) and a keep-alive worker** — latency and total footprint,
  measured above.
- **`System.gc()` after every build (#471)** — it works, and it is a stop-the-world on every edit
  to undo a heap size that should not have been reached.

## Revisit if

- Pkl stops remembering functions across evaluators: then `unpin.pkl` goes. On a pkl upgrade, run
  `scripts/memory/pkl-live.java` with `plain`: if the live set is flat, it has.
- A collector gains true idle uncommit, which would replace the sizing trade.
- The class footprint becomes the target: then it is a native-image or dependency-stack decision,
  and the deciding measurement is a headless native-image build of the pkl evaluation, timed
  against the same workspace.
