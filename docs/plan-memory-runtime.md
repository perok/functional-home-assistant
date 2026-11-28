# Plan: the runtime's memory, from what #710/#711 measured

The Pi's memory rises with every release and never comes back down. #710 and #711 found out
what holds it, but each fix was wrapped in a workaround: a child JVM for the Pkl evaluation,
three heap-ratio flags, and an explicit `System.gc()` after every build. This branch keeps the
measurements, drops the workarounds, and fixes the ordinary case instead: **the process should
hold what it serves, and everything else should be garbage.**

Two questions were answered by measurement before anything was changed, and both changed the
plan. They are recorded here with their runs so nobody re-litigates them by intuition.

## 1. The Pkl floor is bounded. A classloader cannot make it collectable, and a child JVM is not worth it

pkl-core's stdlib is a JVM-wide static, and the Truffle inline caches in its ASTs keep the last
user classes they ran: `BaseModule$ListClass.instance` → `mapIndexed`'s direct-call cache → a
workspace `VmClass` → the module's cached values. `Evaluator.close()` does not reach them. On the
Pi's workspace that is ~85 MB per evaluation, and the live set went `50 → 136 → 204 → 301 → 55 →
71` MB over five edits — it **plateaus** once the caches go megamorphic, so the floor is bounded
at roughly two or three evaluations, not a leak that grows without end.

Was it possible to make that graph collectable in-process? The obvious answer is a disposable
classloader: `evaluateOutputText` returns a `String`, so the boundary is clean, and dropping the
loader would drop the static stdlib and the ASTs with it. It was built and measured
(JDK 25, pkl-core 0.33.0, both on Truffle 25.2.4 and on the shipped 25.4.4.1.1):

| what the child loader does | the loader after `System.gc()` |
|---|---|
| loads a class, nothing else | collected |
| `EvaluatorBuilder.preconfigured()` | collected |
| `…build()`, **no evaluation at all** | **ALIVE**, +7 MB metaspace |
| full evaluation + `close()` | **ALIVE**, +12 MB metaspace per run |

Then the narrowing: a bare `org.graalvm.polyglot.Engine.create()` + `close()` in a child loader,
**with no pkl and no languages on that loader**, pins it too, on both Truffle versions. It is not
pkl's statics; it is a GraalVM/Truffle JVM-global registration made when the engine is created,
before any guest code runs. `LogManager.reset()` after the drop does not release it, and no extra
thread appears. A disposable loader would therefore be *worse* than in-process: ~12 MB of
metaspace per evaluation that can never be unloaded.

**Decision:** accept the bounded ~85 MB floor. No child JVM, no classloader. The floor is measured
as its own line in the harness so it cannot be silently confused with a leak. A child JVM was
also measured to buy only ~16 MB of settled RSS over the heap policy (#711's own table: 464 vs
480 MB) while costing 1.2 s per edit on x86 and a whole process lifecycle, so dropping it costs
little even before the classloader result.

## 2. No collector gives committed memory back by itself. Stay on SerialGC

G1 was the expected answer (JEP 346: return unused committed memory). It was measured instead:
`-Xms64M -Xmx512M`, 4 CPUs, a 120 MB build transient held live and then dropped to a 60 MB live
set, 90 s of true idle, **no explicit GC**, JDK 25 (`scripts/memory/heap-return.java`):

| collector | committed after burst | after 90 s idle | RSS at idle | worst pause |
|---|---|---|---|---|
| SerialGC (today) | 136 MB | 136 MB | **232 MB** | 10 ms |
| G1 default | 250 MB | 252 MB | 247 MB | 7 ms |
| G1 + `G1PeriodicGCInterval=10s` | 250 MB | 252 MB | 254 MB | 7 ms |
| Shenandoah (SATB) | 190 MB | 191 MB | 271 MB | **0.3 ms** |
| Shenandoah (generational) | 189 MB | 191 MB | 271 MB | 0.2 ms |

- **No collector uncommits on its own**, at any interval, over 90 s. G1's periodic GC collects the
  *garbage* (used 248 → 127 MB) but leaves the pages committed. That is why #471's `System.gc()`
  was the part that worked: only a full GC returns committed pages.
- **Serial has the smallest footprint** at this heap size, because it expands conservatively; G1
  sizes a young generation from the allocation rate and sits ~115 MB higher.
- Shenandoah's advantage is pause time (0.2 ms vs 10 ms), which is noise against a build that
  takes seconds; on four slow cores it costs ~40 MB more RSS and concurrent CPU.

**Decision:** keep `-XX:+UseSerialGC`. Shenandoah and G1 are rejected on measurement, not taste.
The idle-memory question is answered by sizing and by not retaining, not by the collector.

## 3. No forced GC. Size the heap instead.

If committed memory never comes back on its own, the options are: let it grow and keep it (today),
force a full GC every build (#471), or ensure it never grows much beyond the live set. The third
is the only one with no stop-the-world and no flags to explain: `-Xmx` sized near the measured
peak build transient, with `-Xms` close enough that the expansion does not repeat.

That number does not exist yet: the previous measurements captured the live set *after* a build,
not the peak *during* one. The harness records both. If the peak turns out to sit far below 512 MB,
the cap comes down and the whole "it never shrinks" problem becomes a constant, not a sawtooth.

## First run: current `main`, this house (x86, 2026-11-28)

The harness was run against the live house with the **bundled starter** — one `home` dashboard
whose sections are queries over the dump. The workspace it had was a 15 November snapshot of the
Pi's workspace, which predates #726 (27 Nov): it still declares `surfaces`, which the current
authoring library no longer has, so it cannot evaluate on main. (The Pi itself runs 0.1.63, which
contains #726, and its workspace works — the snapshot is simply older than the library.) The
numbers below therefore describe a site of comparable *shape* — every entity in the house rendered
as a card — but not the Pi's own files. The Pi's own run happens on the first release that carries
step 2.

`scripts/memory/scenario.sh`, five edits, a full GC before each reading, MiB:

| heap cap | boot | after 5 edits | settled | settled → GC | live after GC |
|---|---|---|---|---|---|
| 512M (today) | 640 | 916 | 916 | 908 | 65 |
| 384M | 604 | 744 | 754 | 752 | 62 |
| 320M | 616 | 703 | 703 | 701 | 59 |
| 256M | 598 | **OOM at edit 2** | — | — | — |
| **320M + trim** | **621** | **660 peak** | **622** | **622** | 59 |

- **The cap is the lever.** 320M is the smallest that survives; 256M dies with
  `OutOfMemoryError` on the second edit and is not a candidate. 320M alone takes the settled
  figure from 916 to 703.
- **The trim is worth 81 MiB.** The same run plus `-XX:TrimNativeHeapInterval=30000`: 703 → 622
  settled, and the ~200 MiB of RSS that NMT does not account for falls by half. That is the glibc
  arena finding from #710 with a number behind the flag.
- **Together the figure is flat**: 621 at boot, ~660 at the peak of a build, 622 settled. The
  "rises and never comes back" shape is gone with no `System.gc()` anywhere — the forced
  collections in the table are the harness's, so the live set is visible, not a fix.
- **The boot state is what remains.** After a full GC at boot the live set is 104 MiB and almost
  all of it is pkl-core's evaluator graph: `SourceSectionLoaded` 127k instances, `VmValueRenderer`
  94k, `FrameWithoutBoxing` 72k, `VmTyped` 36k, `ObjectMember` 35k, `VmListing` 20k,
  `DefaultCallTarget` 19k. Our own built model is `ValueExpr` 8.3k and `Ready$Slot` 4.2k —
  **a couple of megabytes**. So:
  - step 3 is **answered, negatively**: `Prepared` and `Content` are not worth changing, and a
    digest for `Origin` would buy nothing;
  - removing the boot pin would take the evaluation out of the parent JVM, and the measured cost
    of the per-edit child still stands. A reusable worker is the remaining option if that
    figure ever has to come down; nothing measured here requires it.

The harness itself earned its keep three times in these runs: it found that the Pi's workspace no
longer boots on main, that 256M is fatal, and that the trim's 81 MiB is real. That is the case for
keeping it in the repository rather than in a scratch directory.

## The worker: built, measured, removed

The Pi's idle state after a build still carries pkl's pin (285 MiB of tenured), so a second
process was built to hold it: `FH_PKL_EVAL=worker` ran the evaluation in a worker JVM, one process
for the server, kept across an editing session and gone after 60 s idle — the same lifecycle as
`LspBridge`'s pkl-lsp, with a timer instead of a socket. It was tested (its JSON equal to the
in-process JSON, one worker serving two workspaces, an author error crossing as the message) and
then deleted: a flag nobody should set is not worth its weight.

Five edits, `scripts/memory/` with `tree=` (the server plus any child), MiB:

| build | boot | peak over the edits | idle, worker exited |
|---|---|---|---|
| in-process, 320M + trim | 621 | 660 | **622** |
| worker, 320M + trim | 748 | 939 | **562** |
| worker, 320M, no trim | 794 | 928 | 600 at +30 s (still alive) |

The pin moves rather than going away: the worker evaluates in process, so it carries the same
~three pinned evaluations, plus a second JVM's metaspace, code and threads. The parent's own
resident heap is smaller (501 at boot against 636), and the idle figure after it exits is 60 MiB
better — 1.5 points of the Pi's percentage. Against that: +279 MiB at the peak of a burst, and
edits ~2x slower (2269/2765 ms against 1549/1719; even 1053 against 502 once warm), because the
worker is C1-only to keep its start cheap.

**Verdict: removed.** 1.5 points of idle for a second JVM through every edit and double the edit
latency is not a trade for a Pi, so the code went with the verdict and only the numbers remain
(`docs/experiments.md`, "An evaluation worker"). If it is ever revisited: give the worker C2, and
a much shorter idle timeout so the child exists only during a burst — at which point it is the
per-edit child #710 measured, and the same argument applies.

## What is still held, in the order it will be measured

1. **The boot `Prepared` — measured, leave it.** `ServerApp.Assembled.prepared` keeps
   `Map[slug, Dashboard.Validated]` for the life of the process, and after `LiveSite.of` and the
   one boot log line nothing reads `dashboards` again (`ServerApp.scala:524`). But the histogram
   puts the whole built model at a couple of megabytes (`ValueExpr` 8.3k instances, `Ready$Slot`
   4.2k): dropping it would save less than the risk of the change. Recorded, not fixed.
2. **`LiveSite.Entry.origin` — measured, leave it.** `Origin.FromSite(Content(dashboard, access))`
   keeps the decoded built model per slug, forever, only to compare it against the next reload
   (`Server.scala:2141`). Same histogram, same answer: the source model is megabytes, and the
   comparison is on the model on purpose, so a comment-only edit does not repaint. A digest would
   preserve that behaviour but buys nothing measurable.
3. **The minifier's engine — measured, closed.** `Minifier.run` builds an engine, evaluates and
   closes it. A boot with nothing to minify sits at 389–400 MiB; the same boot with the minify
   store cleared peaks at **842–965 MiB during the 590–790 ms batch** and is back to 439–449 at
   serving, 396–403 after the 30 s trim. Two runs, within a few MiB of each other. So
   `Engine.close()` gives the working set back and nothing accumulates per boot; the ~60 MiB that
   remains is the classes and JIT code of having run the engine once, which is the feature's fixed
   cost. Nothing to fix. No separate isolate process appears during the batch — on this
   JDK/GraalVM the engine runs in the server's own address space, so the spike is charged to the
   add-on's RSS and not hidden in a child.
4. **The chart isolate.** `memoizedAcquire` on purpose (ADR 0032). A fixed cost, not a leak; only
   its compiler-thread count is a knob, and #711's one thread is right for a Pi.
5. **The Pkl floor** from §1, accepted: 104 MiB of live set at boot on this house, 59–65 MiB once
   the caches have gone megamorphic. Reported as its own line.

Everything else the earlier work suspected — the eval cache, the parsed `Json`, the CEL trees —
was checked against a histogram and was not a visible retainer.

## Steps

1. **Harness** (`scripts/memory/`) — **done.** Boot the add-on's java line against a copy of a real
   workspace, open SSE clients, edit the entry five times, and record at each step: RSS from
   `/proc/<pid>/status`, NMT categories, heap committed, live set after a full GC where asked, the
   peak *during* the build, and the `site.pkl evaluated in N ms` line. Same readings with and
   without a forced GC. Nothing in this plan is accepted without a line from it.
2. **Diagnostics** (`/system/diagnostics`) — **done.** The process's own RSS
   (`/proc/self/status`), the whole `memory.stat`, `memory.peak`, `memory.events` (OOM counters),
   and one computed `unaccounted` key so the Pi's 300 MB gap between `current` and `anon + file` is
   placed rather than left as a subtraction for the reader. DOCS gets the new sample.
3. **The retention map** — **done, negative.** The histogram at boot and after settling shows the
   served model at a couple of megabytes and pkl's evaluator graph at everything else. Nothing in
   our own retention is worth changing; steps 4's first two candidates are closed.
4. **Fix what the map shows** — **done, nothing to fix.** The only open item was the minifier's
   engine lifecycle, and it returns its pages on close (see above). Nothing else on the list is
   large enough to be worth a code change.
5. **Heap policy** — **measured.** `-Xmx320M` is the smallest cap that survives this house (256M
   dies on the second edit); with the native trim the settled figure is flat at 622 MiB. The
   *default* stays 512M, because a bigger house would OOM at 320; `max_heap` stays the knob and
   DOCS says how to read the number. No explicit GC, no ratio flags.
6. **The worker** — **built, measured and removed** (see above and `docs/experiments.md`). It
   moves the pin to a child instead of removing it: 60 MiB better at idle, 279 worse through an
   edit, and half the speed. The floor is accepted and reported as its own line.

## What is salvaged, and what is left behind

| From | Kept | Left |
|---|---|---|
| #710 | diagnostics (`stat`, `process`), the JFR root path write-up, the measurement method | the child JVM, `FH_PKL_EVAL`, the Pkl-retention framing |
| #710 | `-XX:TrimNativeHeapInterval` or `MALLOC_ARENA_MAX=2` — one of them, as a measured choice for the glibc arenas | both at once by default |
| #711 | `engine.CompilerThreads=1` and the ADR 0032 fact (independent, measured) | `MinHeapFreeRatio`/`MaxHeapFreeRatio`/`-ShrinkHeapInSteps`, `System.gc()` after every build |
| #471 | the finding that a build's garbage is most of the heap | the fix it proposed |
| all | the harness discipline: no number without a run, no run without the flags the image uses | |

The Pi's own figures are still the ones that matter. The Pi was read-only during the earlier
work, so every number above is x86 with `-XX:ActiveProcessorCount=4`; the harness exists so the
same table can be produced on the Pi itself after the first release that carries step 2.

Once step 5 has a number, the three decisions above (§1–§3) move into an ADR of their own with
these runs behind them; this file is the working plan, not the record.
