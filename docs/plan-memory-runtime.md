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

## What is still held, in the order it will be measured

1. **The boot `Prepared`.** `ServerApp.Assembled.prepared` keeps `Map[slug, Dashboard.Validated]`
   — source model, `Ready` tree and templates — for the life of the process. After `LiveSite.of`
   and the one boot log line, nothing reads `dashboards` again (`ServerApp.scala:524`).
2. **`LiveSite.Entry.origin`.** `Origin.FromSite(Content(dashboard, access))` keeps the whole
   decoded built model per slug, forever, only to compare it against the next reload
   (`Server.scala:2141`). Kept *because* the comparison is on the model, not the renderer, so a
   comment-only edit must not repaint. A digest of the model would preserve that behaviour; the
   ADR 0029 rejection does not apply, since this is once per build and not per render. Digests are
   only worth writing if the retained size says so — that is what step 3 measures.
3. **The minifier's isolate.** Already per-batch (`Minifier.run` builds an engine, evaluates and
   closes it), but whether `Engine.close()` returns its RSS promptly was never measured. One run.
4. **The chart isolate.** `memoizedAcquire` on purpose (ADR 0032). A fixed cost, not a leak; only
   its compiler-thread count is a knob, and #711's one thread is right for a Pi.
5. **The Pkl floor** from §1, accepted, reported as its own line.

Everything else the earlier work suspected — the eval cache, the parsed `Json`, the CEL trees —
was checked against a histogram and was not a visible retainer.

## Steps

1. **Harness** (`scripts/memory/`): boot the add-on's java line against a copy of a real workspace,
   open SSE clients, edit the entry five times, and record at each step: RSS from
   `/proc/<pid>/status`, NMT categories, heap committed, live set after a full GC where asked, the
   peak *during* the build, and the `site.pkl evaluated in N ms` line. Same readings with and
   without a forced GC. Nothing in this plan is accepted without a line from it.
2. **Diagnostics** (`/system/diagnostics`): the process's own RSS (`/proc/self/status`), the whole
   `memory.stat`, `memory.peak`, `memory.events` (OOM counters), and one computed `unaccounted`
   key so the Pi's 300 MB gap between `current` and `anon + file` is placed rather than left as a
   subtraction for the reader. DOCS gets the new sample. This ships first because it is the only
   part that cannot be measured without it, and it is independent of every decision above.
3. **The retention map.** Heap dump after boot and after five reloads, dominator tree, split into:
   the served model (`Content`), the boot `Prepared`, minifier/isolate native, the Pkl floor, and
   heap slack. Each gets a number. Entries that are under a megabyte are left alone: the fix would
   cost more in behaviour risk than it returns.
4. **Fix what the map shows**, one commit each, with the harness line before and after. Candidates,
   in order of expected size: drop `prepared.dashboards` once `LiveSite` owns the states; make
   `Origin` hold a digest if §2 measures enough to be worth it; verify `Engine.close()` returns
   memory and fix the lifecycle if it does not.
5. **Heap policy.** From the peak measured in step 1, pick `-Xms`/`-Xmx` and nothing else. Re-run
   the harness with the new numbers; the settled figure should be a constant. Only if the cap
   cannot be chosen safely (a site whose build needs more than the Pi has) does the explicit GC
   come back, and then with its pause cost measured, not inferred.
6. **Nothing about Pkl.** No fork, no classloader. If the floor shows up as more than ~10 % of the
   settled RSS, the answer is still a documented floor plus `max_heap` guidance, not a second JVM.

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
