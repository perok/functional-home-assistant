# Memory scenario harness

The measurements behind [ADR 0036](../../docs/adr/0036-memory-is-a-size-not-a-sweep.md) and the rejected designs in [`docs/experiments.md`](../../docs/experiments.md).
The same workspace, the same flags, the same readings every time, so a fix can be
compared with what it replaced.

## What it needs

- an assembly: `sbt fh-server/assembly` (jars in `target/addon/`);
- a **copy** of a real dashboards directory (`FH_MEM_WORKSPACE`), which is copied again per run —
  the scenario edits it;
- a Home Assistant to read: `SERVER` and `SECRET` in the environment, and that token must be able
  to read the entities the dashboards use. The harness never writes to HA;
- `jcmd`, `curl`, `python3` on the path.

Nothing is written outside `target/memory/` (gitignored).

## The scenario

```sh
FH_MEM_WORKSPACE=~/pi-workspace FH_MEM_SLUGS="inngangsetasje overetasje" \
SERVER=http://192.168.1.174:8123 SECRET=… \
  scripts/memory/scenario.sh base

FH_MEM_WORKSPACE=… FH_MEM_SLUGS=… SERVER=… SECRET=… FH_MEM_GC=-XX:+UseG1GC \
  scripts/memory/scenario.sh candidate
```

It deletes the site-eval and minifier caches (the first boot after a release), boots with the
add-on's own heap and processor count, opens an SSE stream per slug, edits the entry five times,
and records a reading at boot, after the clients, after each edit, and 30 s after the last one.
Each edit's line carries its `evaluated in N ms` and the peak RSS *during* that build.

`NOGC=1` skips the forced collections, so the settled figure is what the supervisor would report
rather than the live set.

Readings: `target/memory/measure-<pid>.txt` (full NMT/heap dumps) and the one-line summaries on
stdout; a class histogram in `target/memory/histo-<tag>.txt`.

## The piece parts

| script | does |
|---|---|
| `run-addon.sh <tag> [flags]` | boots `home-addon/run.sh`'s java line on a workspace copy; `FH_MEM_GC` (default `-XX:+UseSerialGC`), `FH_MEM_MAX_HEAP`/`FH_MEM_MIN_HEAP` (512M/64M) |
| `clients.sh <port> <slug…>` | loads each dashboard and holds its SSE stream open |
| `measure.sh <pid> <label> [gc]` | one RSS / NMT / heap reading; appends to a file |
| `scenario.sh <tag> [flags]` | the whole controlled run above |
| `minify-check.py` | warm vs cold minifier batch, sampling the whole process tree |

## What pkl keeps

`pkl-live.java` prints the live heap after each of six evaluations. `plain` leaves `unpin.pkl` out,
so it shows whether pkl still needs it: 103, 177, 248 MB and then ~31 on pkl 0.33.2, against ~29 every
time with it. Run it on a pkl upgrade. It appends to `site.pkl`, so give it a workspace the harness has
already copied and served:

```sh
FH_PKL_CACHE_DIR=$PWD/target/memory/pkl-cache FH_INSTANCE_URL=http://127.0.0.1:8090 \
  java -Xmx512M -XX:+UseSerialGC -cp target/addon/fh-dashboard.jar \
  scripts/memory/pkl-live.java target/memory/<tag>/ws [plain] | grep RESULT
```

When it grows, a heap dump's dominator tree (Eclipse MAT, VisualVM) names the node that holds the site.

## The collector question

`heap-return.java` is independent of the add-on: it answers whether a collector gives a build's
committed heap back *without* an explicit GC, which is what decides whether `System.gc()` and the
heap-ratio flags are needed at all.

```sh
for c in "-XX:+UseSerialGC" "-XX:+UseG1GC" \
         "-XX:+UseG1GC -XX:G1PeriodicGCInterval=10000" \
         "-XX:+UseShenandoahGC" \
         "-XX:+UseShenandoahGC -XX:ShenandoahGCMode=generational"; do
  java -Xms64M -Xmx512M -XX:ActiveProcessorCount=4 $c scripts/memory/heap-return.java |
    grep RESULT
done
```

## The minifier question

`minify-check.py` answers whether the minifier's engine gives its pages back when it closes:
`Minifier.run` builds an engine per batch, evaluates and closes it, and whether that returns the
RSS was never measured. It boots twice from the same **built** workspace — store warm (no batch),
then cleared (the batch runs) — and samples the whole process tree every 250 ms, so a separate
isolate process would be visible as a child. It prints each boot's eval line too, because the pair
is only comparable when both took the same path (a dump re-render is a full evaluation).

```sh
FH_MEM_WORKSPACE=target/memory/<tag>/ws SERVER=… SECRET=… scripts/memory/minify-check.py
```

2026-11-28, 320M cap with the trim, both boots served from the eval cache, MiB:

```
warm  peak  391 at  7.6s | serving  391 | +10s  391 | +35s  340 | no batch
cool  peak  954 at  4.0s | serving  447 | +10s  447 | +35s  392 | 11 pieces in 847 ms
```

The batch's working set is returned: 954 at its peak, 447 by the time it serves, 392 after the
30 s trim. The ~55 MiB that stays is the classes and JIT code of having run JS once, not retained
data, and it does not grow per boot. No child process appears at the peak — on this JDK/GraalVM
the engine runs inside the server, so the spike is the add-on's own RSS.
