"""Recompute fixed-window quantiles, cost and terminal invariants from a local saturation log."""
from collections import Counter
import json
import math
from pathlib import Path
import sys

from pressure_report import delta


def quantiles(hist):
    n = sum(hist.values())
    total, result = 0, {"success": n}
    for value, count in sorted(hist.items()):
        if value < 0 or type(count) is not int or count <= 0:
            raise ValueError("invalid observation")
        total += count
        for p in (50, 95, 99):
            if total >= math.ceil(n*p/100):
                result.setdefault("p"+str(p), value)
    return result


def aggregate(data, first, last):
    start = data["windows"][first-1] if first else data["initial"]
    end = data["windows"][last-1]
    hist = Counter()
    outcomes = Counter()
    for row in data["windows"][first:last]:
        counts = {int(ms): num for ms, num in row["histogram"].items()}
        if any(row[k] != v for k, v in quantiles(counts).items()) or row["success"] != row["outcomes"].get("ok", 0):
            raise ValueError("inconsistent minute")
        hist.update(counts)
        outcomes.update(row["outcomes"])
    result = quantiles(hist)
    n = result["success"]
    elapsed = end["offset"]-start.get("offset", 0)
    cpu = {"start": start["cgroup"], "end": end["cgroup"]}
    if not n or elapsed <= 0:
        raise ValueError("empty interval")
    return dict(**result, elapsed=round(elapsed, 3), rps=round(n/elapsed, 2), outcomes=dict(outcomes),
                appMs=round(delta(cpu, "ab")/n/1000, 3), dbMs=round(delta(cpu, ["pg"])/n/1000, 3),
                dbMiB=end["cgroup"]["dbMiB"])


def check(data):
    windows = data["windows"]
    if (data["seconds"] != 60*len(windows) or not data["restored"]
            or windows[-1]["offset"] < data["seconds"] or data["clients"] != data["concurrent"]):
        raise ValueError("incomplete pressure or missing restoration")
    overall = aggregate(data, 0, len(windows))
    if (any(overall[k] != v for k, v in data["summary"].items())
            or overall["outcomes"] != data["outcomes"]):
        raise ValueError("inconsistent status totals")
    proof = data["proof"]
    if (any(proof[k] != 0 for k in ["badStatus", "badAnswer", "missingEvents", "wrongTerminal",
                                    "deadlocks", "queue"]) or proof["runs"] != overall["success"]
            or proof["eventCount"] != proof["runs"]*4 or set(overall["outcomes"]) != {"ok"}):
        raise ValueError("client results or database invariants failed")
    for i, row in enumerate(windows):
        if row["rps"] != aggregate(data, i, i+1)["rps"]:
            raise ValueError("inconsistent throughput")
        for name in ("a", "b", "pg"):
            if row["cgroup"][name].get("memory", {}).get("oom_kill", 0):
                raise ValueError("OOM kill")
    return dict(overall=overall, periods=[aggregate(data, i, min(i+10, len(windows)))
                                         for i in range(0, len(windows), 10)])


if __name__ == "__main__":
    f = Path(__file__).resolve().parents[1]/"docs/verification/19-saturation.json"
    d = json.loads((Path(sys.argv[1]) if len(sys.argv) > 1 else f).read_text("utf8"))
    computed = check(d)
    if d.get("computed", computed) != computed:
        raise SystemExit("unexpected aggregate")
    print(json.dumps(computed, indent=2))
