"""Recompute cost per confirmed response and latency percentiles from phase 18 cgroup samples."""
import json
import math
from pathlib import Path
import sys


def delta(row, replicas, key="usage_usec"):
    values = [row["end"][r][key] - row["start"][r][key] for r in replicas]
    if any(value < 0 for value in values):
        raise ValueError("container counter reset")
    return sum(values)


def latency(levels):
    rows = [r for level in levels for r in level["samples"] if r[1] == "ok"]
    if not rows:
        raise ValueError("no successful requests")
    p95 = sorted(r[2] for r in rows)[math.ceil(0.95 * len(rows)) - 1]
    return dict(ok=len(rows), rps=round(len(rows) / sum(l["seconds"] for l in levels), 2),
                p95ms=p95)


def score(records):
    levels = [level for row in records for level in row["levels"]]
    metrics = latency(levels)
    ok = metrics["ok"]
    total = sum(len(l["samples"]) for l in levels)
    if sum(l["ok"] for l in levels) != ok:
        raise ValueError("inconsistent completion counts")
    app = sum(delta(r, ("a", "b")) for r in records)
    db = sum(delta(r, ("pg",)) for r in records)
    throttle = sum(delta(r, ("a", "b"), "throttled_usec") for r in records)
    metrics.update(attempts=total, failed=total-ok,
                   appMs=round(app / ok / 1000, 3), dbMs=round(db / ok / 1000, 3),
                   combinedMs=round((app+db) / ok / 1000, 3),
                   throttledSeconds=round(throttle / 1e6, 3))
    for name, reuse, bounded in [("connection", True, False), ("bounded", True, True),
                                 ("short", False, False)]:
        matching = [l for l in levels if l["reuse"] == reuse and l["bounded"] == bounded]
        if matching:
            metrics[name] = latency(matching)
    return metrics


def summarize(runs):
    summary = {}
    for arm, probes in runs.items():
        summary[arm] = {
            "warm": score([probes["warm"]]),
            "reuse": score([probes[str(i)] for i in range(3)])
        }
        short = [v for k, v in probes.items() if k.startswith("short")]
        if short:
            summary[arm]["short"] = score(short)
        if "mixed17" in probes:
            summary[arm]["mixed17"] = score([probes["mixed17"]])
    return summary


if __name__ == "__main__":
    default = Path(__file__).resolve().parents[1] / "docs/verification/18-performance.json"
    report = json.loads((Path(sys.argv[1]) if len(sys.argv) > 1 else default).read_text("utf8"))
    result = summarize(report["runs"])
    if result != report["summary"]:
        raise SystemExit("Summary differs from request or cgroup data")
    for name, rows in result.items():
        for mode, metrics in rows.items():
            print(name, mode, metrics)
