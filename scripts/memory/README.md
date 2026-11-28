# Memory scenario harness

The measurements behind [`docs/plan-memory-runtime.md`](../../docs/plan-memory-runtime.md).
The same workspace, the same flags, the same readings every time, so a fix can be
compared with what it replaced.

## What it needs

- an assembly: `sbt fh-datastar-view/assembly` (jars in `target/addon/`);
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
