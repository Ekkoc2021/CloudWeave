"""Recompute the offline Studio comparison. No network or project credentials."""
import argparse
import hashlib
import json
import math
from pathlib import Path
from statistics import median

ARCHIVE = Path(__file__).resolve().parents[1] / "docs/verification/21-performance.json"
TOOLS = {
    "http_get": ["biz_ticket"],
    "http_json": ["biz_bundle"],
    "mcp": ["combo_lookup_bundle"],
    "routed": ["biz_bundle"],
    "deferred": ["load_skill", "search_tools", "biz_bundle"],
}


def require(valid, message):
    if not valid:
        raise ValueError(message)


def percentiles(values):
    times = sorted(values)
    require(all(math.isfinite(t) and t > 0 for t in times), "invalid duration")
    return [times[math.ceil(len(times) * q) - 1] for q in (.50, .95)]


def verify(archive, jar):
    report = json.loads(archive.read_text(encoding="utf-8"))
    require(report["synthetic"] is True and report["warmup"] == 3 and report["rounds"] == 30,
            "expected the complete synthetic run")
    if jar:
        require(hashlib.sha256(jar.read_bytes()).hexdigest() == report["jarSha256"],
                "different application artifact")
    samples = report["samples"]
    require(samples.keys() == TOOLS.keys(), "unexpected experiment groups")
    print(report["applicationRevision"], "P50 / P95 ms (nearest rank)")
    for arm, tools in TOOLS.items():
        records = samples[arm]
        require(len(records) == report["rounds"], arm)
        expected_events = 14 if arm == "deferred" else 8
        require(all(r["calls"] == tools and r["events"] == expected_events for r in records), arm)
        print(arm, *percentiles(r["ms"] for r in records))

    legacy = report["legacyMcp"]
    require(legacy.keys() == {"static", "dynamic", "deferred"}, "legacy groups")
    print("Legacy MCP median / P95 ms / first schema bytes")
    for arm, series in legacy.items():
        times = series["ms"]
        require(len(times) == 8 and series["firstSchemaBytes"] > 0, arm)
        print(arm, round(median(times), 3), percentiles(times)[1], series["firstSchemaBytes"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, default=ARCHIVE)
    parser.add_argument("--jar", type=Path, help="also check the archived build digest")
    args = parser.parse_args()
    verify(args.archive, args.jar)
