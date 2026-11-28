#!/usr/bin/env python3
"""Does the minifier's engine give its pages back when it closes?

The chart engine is memoised for the life of the process; the minifier's is
built per batch and closed. This boots the add-on twice from the same built
workspace — once with the minify store warm (no batch), once with it cleared
(the batch runs) — and samples the whole process tree every 250 ms, so a
separate isolate process, if there were one, would show up as a child.

No build integration: run it against a workspace a scenario has already
built, so the site comes from the eval cache and the only variable is the
engine:

  FH_MEM_WORKSPACE=target/memory/<tag>/ws SERVER=… SECRET=… \\
    scripts/memory/minify-check.py

Reads RSS in MiB at serving, +10 s and +35 s (the trim ships at 30 s), and
the peak during the boot. `FH_MEM_MAX_HEAP` defaults to 320M here to match
docs/plan-memory-runtime.md, and the trim flag is passed as the image sets it.
"""

import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = Path(os.environ.get("FH_MEM_DIR", ROOT / "target" / "memory"))
CACHE = OUT / "pkl-cache"
TRIM = "-XX:TrimNativeHeapInterval=30000"

if not os.environ.get("FH_MEM_WORKSPACE"):
    sys.exit("set FH_MEM_WORKSPACE to a built workspace (a scenario's ws/ directory)")
WS = os.environ["FH_MEM_WORKSPACE"]
for var in ("SERVER", "SECRET"):
    if not os.environ.get(var):
        sys.exit(f"set {var} (the add-on needs them to boot)")


def tree(pid):
    """Every process under pid, as (pid, comm, RSS MiB)."""
    kids = {}
    for d in os.listdir("/proc"):
        if not d.isdigit():
            continue
        try:
            data = open(f"/proc/{d}/stat", "rb").read().decode(errors="ignore")
        except OSError:
            continue
        # comm may hold spaces and parens: fields start after the last ")".
        ppid = int(data.rsplit(")", 1)[1].split()[1])
        kids.setdefault(ppid, []).append(int(d))
    seen, out, stack = set(), [], [pid]
    while stack:
        p = stack.pop()
        if p in seen:
            continue
        seen.add(p)
        try:
            status = open(f"/proc/{p}/status").read()
            comm = re.search(r"^Name:\s*(.*)$", status, re.M).group(1).strip()
            rss = int(re.search(r"^VmRSS:\s*(\d+)", status, re.M).group(1)) // 1024
        except (OSError, AttributeError):
            continue
        out.append((p, comm, rss))
        stack.extend(kids.get(p, []))
    return out


def boot(tag, port, clear):
    for name in clear:
        shutil.rmtree(CACHE / name, ignore_errors=True)
    shutil.rmtree(OUT / tag, ignore_errors=True)
    env = dict(os.environ)
    env["PORT"] = str(port)
    env.setdefault("FH_MEM_MAX_HEAP", "320M")
    log = OUT / tag / "out.log"
    proc = subprocess.Popen(
        [str(ROOT / "scripts" / "memory" / "run-addon.sh"), tag, TRIM],
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    started = time.time()
    samples, serving = [], None
    while time.time() - started < 150:
        try:
            text = log.read_text(errors="ignore")
        except OSError:
            text = ""
        # The script execs java, so proc.pid is the server's own pid.
        samples.append((round(time.time() - started, 1), tree(proc.pid)))
        if serving is None and "Dashboards serving" in text:
            serving = time.time() - started
        if serving is not None and time.time() - started > serving + 40:
            break
        if proc.poll() is not None and serving is None:
            sys.exit(f"{tag}: the server died after {round(time.time() - started, 1)}s")
        time.sleep(0.25)

    text = log.read_text(errors="ignore")

    def at(offset):
        if serving is None:
            return samples[-1]
        return next((s for s in samples if s[0] >= serving + offset), samples[-1])

    def total(procs):
        return sum(rss for _, _, rss in procs)

    peak = max(samples, key=lambda s: total(s[1]))
    batches = [line.strip() for line in text.splitlines() if "minified" in line]
    evals = [
        line.strip()
        for line in text.splitlines()
        if "evaluated in" in line or "eval cache" in line
    ]
    print(
        f"{tag:5s} peak {total(peak[1]):4d} at {peak[0]:5.1f}s"
        f" | serving {total(at(0)[1]):4d} | +10s {total(at(10)[1]):4d}"
        f" | +35s {total(at(35)[1]):4d}"
        f" | procs at peak {[(comm, rss) for _, comm, rss in peak[1]]}"
        f" | {(batches[0].split(' - ')[-1] if batches else 'no batch')}"
        f" | {(evals[0].split(' - ')[-1] if evals else 'no eval')}"
    )
    proc.send_signal(signal.SIGTERM)
    try:
        proc.wait(timeout=20)
    except subprocess.TimeoutExpired:
        proc.kill()


if __name__ == "__main__":
    base = int(os.environ.get("FH_MEM_PORT", "8101"))
    boot("warm", base, [])
    boot("cool", base + 1, ["fh-minified"])
