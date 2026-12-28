"""Closed-loop two-node saturation. Only fixed loopback lab origins, synthetic fixture and quota."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import argparse
import json
import math
import os
from pathlib import Path
import threading
import time

import pressure_check as pressure
from smoke import BASE, request

QUOTA = "/admin/governance"


def summarize(histogram):
    cumulative = 0
    n = sum(histogram.values())
    result = dict(success=n)
    for ms, count in sorted(histogram.items()):
        cumulative += count
        for p in (50, 95, 99):
            if cumulative >= math.ceil(p*n/100):
                result.setdefault("p"+str(p), ms)
    return result


def run(seconds, clients, output, collect=lambda: {}, expected_revision=0, workload=None):
    if (BASE != pressure.ORIGINS[0] or os.getenv("CW_SOAK") != "isolated"
            or not 60 <= seconds <= 7200 or not 1 <= clients <= 12 or output.exists()):
        raise SystemExit("Use dedicated loopback replicas, 1-12 clients and a new output file")
    before = request(QUOTA)
    if before["revision"] != expected_revision:
        raise SystemExit("Lab quota revision differs from expected value")
    if workload:
        agent, payload = workload()
    else:
        agent, payload = pressure.app("saturate", pressure.model("ok"), None, timeoutSeconds=25), None
    uri = "/v1/agents/"+agent+"/runs"
    # Keep the original concurrency ceiling. Avoid benchmarking the minute-rate limiter.
    config = dict(before["config"], qps=300, rpm=15000)
    record = dict(seconds=seconds, clients=clients, qps=config["qps"], rpm=config["rpm"],
                  concurrent=config["concurrent"], windows=[], series="durationMs -> completions")
    lock = threading.Lock()
    local_rows = []
    total = Counter()
    statuses = Counter()
    stop = threading.Event()

    def client(i):
        while not stop.is_set() and time.monotonic() < end:
            row = pressure.sample(i, uri, agent, True, None, payload)
            with lock:
                status = row[1] if len(row) < 7 else row[1] + '/' + row[6]
                local_rows.append((status, round(row[2])))
            if row[1] != "ok":
                time.sleep(.05)

    def stats():
        # Monitoring is idle for a minute between reads, longer than HTTP keep-alive.
        pressure.soak.ORIGINS = pressure.ORIGINS
        pressure.local.reuse = False
        return dict(runtime=[pressure.send(i, "/admin/instance/runtime") for i in (0, 1)], **collect())

    def save():
        temp = output.with_suffix(".partial")
        temp.write_text(json.dumps(record, separators=(",", ":"))+"\n", encoding="utf8")
        temp.replace(output)

    def flush():
        with lock:
            now = time.monotonic()
            batch = local_rows.copy()
            local_rows.clear()
        hist = Counter(ms for status, ms in batch if status == "ok")
        counts = Counter(status for status, _ in batch)
        total.update(hist)
        statuses.update(counts)
        offset = round(now-start, 3)
        prev = record["windows"][-1]["offset"] if record["windows"] else 0
        values = dict(offset=offset, outcomes=dict(counts), **summarize(hist))
        values["rps"] = round(sum(hist.values())/max(.001, offset-prev), 2)
        print(values, flush=True)
        record["windows"].append(dict(**values, histogram=dict(hist), **stats()))
        record.update(summary=summarize(total), outcomes=dict(statuses))
        save()

    changed = request(QUOTA, dict(expectedRevision=expected_revision, enabled=True, config=config), "PUT")
    try:
        record["initial"] = stats()
        record["startUtc"] = datetime.now(timezone.utc).isoformat()
        start = time.monotonic()
        end = start+seconds
        with ThreadPoolExecutor(clients) as pool:
            jobs = [pool.submit(client, i) for i in range(clients)]
            try:
                for tick in range(60, seconds, 60):
                    time.sleep(max(0, start+tick-time.monotonic()))
                    flush()
                    for job in jobs:
                        if job.done():
                            job.result()
                    if output.with_suffix(".stop").exists():
                        raise RuntimeError("Operator requested stop")
                for job in jobs:
                    job.result()
                flush()
            finally:
                stop.set()
    finally:
        # A concurrent operator change must win. Never reload its revision just to overwrite it.
        request(QUOTA, dict(expectedRevision=changed["revision"], enabled=True,
                            config=before["config"]), "PUT")
    record["restored"] = request(QUOTA)["config"] == before["config"]
    save()
    print(record["summary"], record["outcomes"], "quota restored", record["restored"], flush=True)
    assert statuses["ok"] > 0 and len(statuses)==1 and record["restored"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--seconds", type=int, default=1800)
    parser.add_argument("--clients", type=int, default=12)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--expected-revision", type=int, default=0)
    args = parser.parse_args()
    run(args.seconds, args.clients, args.output, expected_revision=args.expected_revision)
