# FH Dashboard

Dashboards for Home Assistant that you write as code. Each one is a
[Pkl](https://pkl-lang.org) file: typed, checked before it is served, and
with editor completion for your own entities. The add-on renders them on the
server and keeps every open browser live as states change, so a wall tablet
gets a fast page that only redraws what moved.

- **Signed in through Home Assistant.** It opens from the sidebar, and a
  button can only act on what the dashboard you are viewing declares.
- **Edit and see it.** Change a file and every open browser repaints, no
  restart.
- **Knows your house.** Your devices, areas and floors are generated into
  typed names, kept current as the registry changes.

## Getting started

Install the add-on and start it, then open **FH Dashboard** in the sidebar.

On first start the add-on puts a starter workspace in
`<ha config>/fh-dashboards/`, where the Samba, SSH and File editor add-ons
can reach it. `site.pkl` there names every page you serve, and
`components.pkl` holds the defaults every card starts from.

To write dashboards, read
[Writing dashboards](https://github.com/perok/functional-home-assistant/blob/main/docs/writing-dashboards.md).
To make your own kind of card,
[Writing your own components](https://github.com/perok/functional-home-assistant/blob/main/docs/writing-components.md).

### Re-seeding

The starter `site.pkl` is written only when there is none, together with a
`components.pkl` if that is missing too. To get a fresh copy, move yours
elsewhere and restart. You never need to for an upgrade: the
card library comes with the add-on, not in this folder.

## Options

| Option | Description |
|---|---|
| `watch_registry` | Rebuild the entity dump automatically on HA registry changes (default `true`). When off, it is rebuilt once after each start. A new dump is swapped in only if every dashboard that builds today still builds. Automatic rebuilds are at least 30 seconds apart, and the log warns, naming the entities, when your home changes three times within an hour. |
| `max_heap` | JVM max heap as a `-Xmx` value — `"512M"` (the default), `"1G"`. A ceiling, not a reservation. Raise it if a large house or a big workspace runs out. |
| `min_heap` | JVM starting heap as a `-Xms` value — `"64M"` by default. This is the end that decides the idle footprint; raise it with `max_heap` if the collector is visibly growing and shrinking. |
| `memory_tracking` | Add the native-memory breakdown to `GET /system/diagnostics` (default `false`). Costs a few percent, and takes effect on restart — the JVM cannot start tracking while running. |
| `language_server` | What helps you write Pkl in the editor: `pkls` (the default) or `pkl-lsp`, Apple's own. `pkl-lsp` starts slower and needs about 300 MB while the editor is open, against 20 MB; choose it if the editor marks something as wrong that builds. |
| `otlp_endpoint` | Send traces to an OpenTelemetry collector, e.g. `"http://192.168.1.50:4318"`. Empty (the default) means tracing is off and the OpenTelemetry SDK is never started. |

## Memory

The add-on is a JVM, so what the supervisor reports is its heap plus the
runtime's own overhead — metaspace, JIT code cache, GC structures, thread
stacks. That overhead is a fixed cost of running Scala on a JVM, not a leak.

Both ends of the heap are set to numbers rather than to fractions of the
machine: it starts at 64 MB and grows only as the workload needs, up to
`max_heap` (512 MB by default). Building the dashboards — at start, and again
after every edit — is the burst, and the heap keeps the size it grew to: the
collector does not hand it back on its own, so `max_heap` decides the resting
figure and not only the ceiling.

That makes it a memory choice as well as a safety limit. On a house with ten
dashboards, five edits in a row settled at 678 MB with 384 MB of heap, 550 MB
with 256 MB and 518 MB with 224 MB. `"256M"` is a good first try for a house
like that; raise it again if the log shows an OutOfMemoryError, or if the
`MarkSweepCompact` count in the reading below climbs while nobody edits. The add-on also hands
unused native memory back to the operating system every 30 seconds, which is
worth ~80 MB of the figure and is not affected by `max_heap`.

### Seeing where it actually goes

`GET /system/diagnostics` reports it, as JSON. It needs a Home Assistant
admin, like the rest of `/system`, and it reports sizes and counts only —
never dashboard content or who is signed in.

```jsonc
{
  "container": {
    "current": 412844032,     // what the supervisor's percentage is computed from
    "max": "max",             // add-ons get no memory limit; see below
    "peak": 512376832,        // the highest `current` since boot
    "anon": 331739136,        // memory the add-on actually allocated
    "file": 81104896,         // page cache it is charged for but did not allocate
    "unaccounted": 0,         // current - anon - file: kernel, sock, shmem, ...
    "stat": {                 // the whole memory.stat, for the breakdown
      "anon": 331739136, "file": 81104896, "kernel": 40116224, "sock": 4096
    },
    "events": { "low": 0, "high": 0, "max": 12, "oom": 0, "oom_kill": 1 }
  },
  "process": {                // this JVM alone, not the container it sits in
    "VmRSS": 401162240, "RssAnon": 331739136, "RssFile": 69423104,
    "RssShmem": 0, "VmSwap": 0
  },
  "jvm": {
    "heap":    { "used": 48234496, "committed": 67108864, "max": 536870912 },
    "nonHeap": { "used": 91234816, "committed": 96468992, "max": null },
    "pools":   { "Metaspace": {}, "Compressed Class Space": {}, "CodeHeap ...": {} },
    "gc":      [ { "name": "Copy", "count": 41, "ms": 388 } ],
    "threads": 34,
    "uptimeMs": 903114
  },
  "nmt": null               // the full NMT summary when memory_tracking is on
}
```

Four fields answer most questions on their own. **`container.file`** is page
cache — the add-on is charged for it in the figure the UI shows, but it is not
the JVM's doing, so subtract it before concluding anything. **`container.max`**
is the literal `"max"`: the supervisor puts no memory limit on an add-on, which
is exactly why the heap is given a number here instead of a percentage of
"available" memory. **`container.unaccounted`** is what is neither the JVM's
memory nor page cache — kernel structures, sockets, shmem — and `stat` is its
itemised breakdown. And **`process`** is the server's own RSS, split the same
way the kernel splits it, so `container.anon` can be checked against what the
process actually maps: the gap between them is other processes and page cache.

`container.peak` and `container.events` answer "did it ever come close?" without
waiting for it to happen again: `events.max` counts the times `current` reached
the limit and `events.oom_kill` the times the kernel killed something in the
container.

For the native breakdown that the pools do not cover — GC structures, thread
stacks — set `memory_tracking: true`, restart, and read the `nmt` field.

### When it is stuck rather than large

Two more admin endpoints, both plain text, for the other kind of problem:

- **`GET /system/diagnostics/threads`** — a JVM thread dump, lock information
  included. What shows a deadlock, or a pool with every thread blocked on the
  same monitor.
- **`GET /system/diagnostics/fibers`** — a cats-effect fiber dump. The thread
  dump *cannot* replace this: almost all of the server's work runs as fibers
  multiplexed over a handful of carrier threads, so a thread dump taken while a
  dashboard is stuck shows an idle worker pool and says nothing about which
  fiber is parked. This is the one that names it.

They are separate from the report above because they are large, meant to be
read rather than parsed, and because taking a thread dump pauses every thread —
not a price to pay for asking how much memory is in use.

### If you would rather use a terminal

The image ships `jcmd`, `jmap`, `jstat` and Flight Recorder, so with the SSH
add-on you can go straight at the process. PID 1 is the base image's init, so
ask `jcmd -l` for the JVM's:

```sh
C=$(docker ps --format '{{.Names}}' | grep fh_dashboard)
docker exec "$C" jcmd -l                      # -> "<pid> /opt/fh-dashboard.jar"
docker exec "$C" jcmd <pid> GC.heap_info
```

For a slow page open rather than a large one, record a profile into the
add-on's `/data` and copy it out:

```sh
docker exec "$C" jcmd <pid> JFR.start settings=profile duration=60s \
  filename=/data/fh.jfr
docker cp "$C":/data/fh.jfr .
```

## Telemetry (optional)

`GET /system/diagnostics` says how much the add-on is using. It does not say
where a slow *page open* went, because the phases a dashboard request goes
through — reading the entity store, minting the session, and the walk that
renders and writes the document — take their time separately.

Set `otlp_endpoint` to a collector and you get traces and metrics for every
request in and every call out, under the standard OpenTelemetry `http.*` names
(the add-on uses the official http4s middleware, so a collector that has never
heard of this project still understands the data).

On top of those, the spans that are specific to what this add-on does:

- `dashboard.page.store` — reading the live entity state for a page.
- `dashboard.page.walk` — the render and the write, tagged with the number of
  nodes painted. Usually the one worth looking at: the document is rendered
  *as the response body is streamed*, so its cost is invisible to anything
  timing the handler.
- `dashboard.stream.open` — what a page's live connection is sent when it
  opens or reconnects, such as a phone coming back to the app. Tagged with how
  it caught up (`fh.opening`: `resume` sends only what changed, `repaint` the
  whole page again, with `fh.repaint.reason`; `reload` asks the page to
  reload), and the frames and bytes it sent. A reopened app does not load the
  page again, so `dashboard.page.walk` does not see this.
- `dashboard.prepare`, with `.dump` and `.eval` beneath it — fetching the
  entity dump and evaluating every dashboard. Not a request, so no HTTP span
  covers it, and it runs on every registry-driven refresh rather than only at
  boot.
- `ha.entities.apply` — one span per frame of entity state arriving from Home
  Assistant, tagged with how many entities were in it. This one is
  high-frequency by nature; if it is more than your collector wants, that is
  what `OTEL_TRACES_SAMPLER` is for.

Metrics of its own, alongside the conventional `http.*` ones:

- `fh.page.nodes` — nodes painted by one page open. Sampling makes the span
  attribute of the same name a guess about the whole; this is not.
- `fh.ha.entities` — entity states applied from the feed. Its rate is how fast
  the house is moving.
- `fh.sessions.live` — dashboard sessions currently registered.

There is no instrument for how long a dashboard build takes: that is the
`dashboard.prepare` span's own duration, and a collector that derives latency
metrics from spans (Tempo's metrics generator does, and the `otel-lgtm` image
below turns it on) already produces the series.

Log lines go to the collector too, as OpenTelemetry records carrying the trace
and span they were written inside — so the slow trace and the warning that
explains it find each other without matching text by hand. They keep going to
the add-on's Log tab exactly as before, with `trace_id` and `span_id` on the
line for reading by eye.

The request path is kept in spans (it names the dashboard) but the **query
string is dropped**, because the Home Assistant login redirect arrives as
`/auth/callback?code=…` and an authorization code must not leave the machine
in telemetry.

### If you have no collector

You need one container and no configuration. On any machine on the LAN:

```sh
docker run -p 3000:3000 -p 4317:4317 -p 4318:4318 \
  -p 3200:3200 -p 9090:9090 -p 3100:3100 grafana/otel-lgtm
```

Then set `otlp_endpoint` to `http://<that machine>:4318` and open Grafana on
port 3000 — traces land in Tempo, metrics in Prometheus, logs in Loki. The
image bundles all four behind an OpenTelemetry collector and needs no setup of
its own. The three extra ports are Tempo, Prometheus and Loki themselves, worth
publishing if you want to query their APIs rather than click through Grafana.

Note that 4317/4318 are the collector's **receiving** ports: the add-on pushes
to them. Nothing scrapes the add-on, and for traces nothing could — a trace is
a stream of completed spans rather than a current value, so there is no pull
protocol for it.

4318 is OTLP over HTTP and 4317 is gRPC. The add-on sends HTTP, since that is
the port every example names; point `otlp_endpoint` at 4317 instead and you
must also set `OTEL_EXPORTER_OTLP_PROTOCOL=grpc`, or every export fails.

### What it costs

**With no endpoint set, nothing.** The OpenTelemetry SDK is never constructed,
so the spans are no-op calls and the exporter classes are never loaded.

**With an endpoint set but nothing listening, still nothing that grows.** The
SDK's batch processor holds a fixed-size queue of 2048 spans and drops on
overflow rather than blocking or growing — so an unreachable or switched-off
collector costs dropped spans and a warning, never memory. If you stop the
collector, you can leave the endpoint set.

Everything else about the exporter — protocol, headers, sampling, extra
resource attributes — is configured with the standard `OTEL_*` environment
variables rather than an option per setting.

## Direct port (optional)

The dashboards are also available on host port 8080 if you map it in the
add-on's network configuration. You log in there with your Home Assistant
account, and the editor and the `/system` admin pages need an admin.

Only a page with `access = c.access.public` is open to anyone who can
reach the port, its buttons included. That is what `public` is for, such as a
wall tablet.

**Writing dashboards on another machine** needs an admin's token. Create a
long-lived access token in Home Assistant (your profile, under Security), and
in your workspace directory run `fh login`, then `fh init <address>`. If the
workspace is from before this was needed, run `fh update`, `fh login` and
`fh pull`.

The port speaks plain HTTP, so a login can be read by others on the network.
Map it only on a network you trust, and do not open it to the internet.

## Behind your own nginx (optional)

An HTTPS address of your own also lets you install the dashboard as an app, and
shows the last page you had when there is no connection. The direct port cannot:
browsers allow both only over HTTPS. The copies stay on the device until you log
out.

Skip this if you only open the add-on through Home Assistant. If your own nginx
forwards to the direct port, it needs two things:

- **Let WebSockets through**, or the editor completes nothing and marks no mistakes
  as you type. Its status bar then says *Pkl help is blocked*, and so does the
  add-on's log. Everything else works without, so this is easy to miss.
- **Compress the dashboards**: a 363 KB page goes over the network as about 42 KB.
  nginx compresses pages as soon as `gzip` is on, but the live updates only when
  you name their type.

**Nginx Proxy Manager** has WebSockets off for a new proxy host. Open the host, turn
on **Websockets Support**, and put this under **Advanced** (`gzip on` is there
already):

```nginx
gzip_types text/event-stream text/css text/javascript application/javascript;
```

**Plain nginx**, inside your `server { … }`:

```nginx
location / {
    proxy_pass http://192.168.1.50:8080;   # Home Assistant's address, the direct port

    # Compress pages and live updates.
    gzip on;
    gzip_types text/event-stream text/css text/javascript application/javascript;

    # Logging in sends you back to the address these name.
    proxy_set_header Host $http_host;
    proxy_set_header X-Forwarded-Proto $scheme;

    # The editor's connection.
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection $http_connection;
}
```

Do not add `proxy_ignore_headers X-Accel-Buffering`. The add-on sends that
header to make nginx pass each update on at once; with it ignored, compressed
updates arrive seconds late.

Do not set `tcp_nodelay off` either. It is on unless you turn it off, in Nginx
Proxy Manager too, and without it the end of a page or an update can arrive
40 ms late. The add-on sets the same on its side.

To check the compression, open a dashboard with the browser's developer tools on the Network
tab. Both the page and the request named `patch` should have the response
header `content-encoding: gzip`.

## Third-party components

The add-on shrinks your dashboards' CSS and JavaScript with a small program
compiled from [Lightning CSS](https://github.com/parcel-bundler/lightningcss)
(Mozilla Public License 2.0; its source is at that link, used unmodified) and
[Oxc](https://github.com/oxc-project/oxc) (MIT).

Charts are drawn in the browser by [ApexCharts](https://apexcharts.com), under
[its own licence](https://github.com/apexcharts/apexcharts.js/blob/main/LICENSE.md).
It is free for individuals, non-profits and organisations with less than 2
million US dollars a year; a larger organisation needs a licence from
ApexCharts to use the add-on.
