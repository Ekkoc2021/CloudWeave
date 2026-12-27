"""Recalculate phase 19 from raw client completions and cgroup v2 counters. No network."""
import argparse
from collections import Counter
import json
from math import ceil
from pathlib import Path
from statistics import mean, pstdev

from pressure_report import delta, latency, score

OUT = Path(__file__).resolve().parents[1] / "docs/verification/19-performance.json"
NAMES = {"before": "baseline", "final": "trial", "off": "poll25", "release": "release",
         "c1": "c1", "hot": "hot"}


def variation(rates):
    return round(100 * pstdev(rates) / mean(rates), 2)


def group(rows):
    result = latency(rows)
    n = result["ok"]
    rates = []
    counts = Counter()
    for r in rows:
        statuses = Counter(s[1] for s in r["samples"])
        rate = round(statuses["ok"] / r["seconds"], 2)
        if (r["outcomes"] != statuses or abs(r["rps"] - rate) > .011
                or sum(s[6] for s in r["samples"] if s[1] == "ok") != r["inline"]):
            raise ValueError("Inconsistent samples")
        counts.update(statuses)
        rates.append(r["rps"])

    def cost(replicas):
        return round(sum(delta(row, replicas) for row in rows) / (n*1000), 3)

    result.update(rates=rates, cvPct=variation(rates), appMs=cost("ab"), dbMs=cost(["pg"]),
                  combinedMs=cost(["a", "b", "pg"]), outcomes=counts, attempts=sum(counts.values()),
                  inline=sum(r["inline"] for r in rows),
                  throttleSec=round(sum(delta(r, "ab", "throttled_usec") for r in rows)/1e6, 3))
    for index, label in enumerate(["submit", "stream", "get"], 3):
        values = sorted(s[index] for r in rows for s in r["samples"] if s[1] == "ok")
        result[label+"P95ms"] = values[ceil(.95*n)-1]
    return result


def legacy(row):
    summary = score([row])
    rates = [round(level["ok"]/level["seconds"], 2) for level in row["levels"]]
    outcomes = Counter(s[1] if len(s) < 7 else s[1]+"/"+s[6]
                       for level in row["levels"] for s in level["samples"])
    summary.update(rates=rates, cvPct=variation(rates), outcomes=outcomes)
    return summary


def summarize(runs):
    result = {}
    for arm, data in runs.items():
        main = data["matrix"]
        if len(main) != 23 or sum(r["phase"] == "warm" for r in main) != 4:
            raise ValueError("incomplete matrix")
        result[arm] = {"warm": group(main[:4])}
        for origin, mode, count in [("bridge", "keep8", 5), ("bridge", "short12", 5),
                                    ("bridge", "bound16", 3), ("forward", "keep8", 3),
                                    ("forward", "short16", 3)]:
            rows = [r for r in main if (r["path"], r["mode"]) == (origin, mode)
                    and r["phase"] != "warm"]
            if len(rows) != count or any(len(r["samples"]) != (320 if origin == "bridge" else 192)
                                         for r in rows):
                raise ValueError("invalid workload")
            result[arm][origin+"/"+mode] = group(rows)
        for mode, row in data["original"].items():
            result[arm]["original/"+mode] = legacy(row)
        if "clean" in data:
            result[arm]["windowCleared/short"] = legacy(data["clean"])
        if "paced" in data:
            for mode, count in [("keep8", 4), ("pace80", 4), ("pace45", 3)]:
                rows = [r for r in data["paced"] if r["mode"] == mode]
                if len(rows) != count:
                    raise ValueError("incomplete pacing run")
                result[arm]["paced/"+mode] = group(rows)
    return result


def assemble(directory):
    runs = {}
    for name, arm in NAMES.items():
        def load(series):
            return json.loads((directory/(series+".json")).read_text("utf8"))
        data = {"matrix": load("matrix19-"+name), "original": {}}
        if arm != "poll25":
            data["original"] = {mode: load("original19-"+name+"-"+mode) for mode in ("short", "reuse")}
        if name == "hot" and (directory/"original19-clean-short.json").exists():
            data["clean"] = load("original19-clean-short")
        if (directory/("paced19-"+name+".json")).exists():
            data["paced"] = load("paced19-"+name)
        runs[arm] = data
    return dict(synthetic=True, arms=dict(baseline="a53731f", trial="1e8932c",
                poll25="1e8932c inline=0 relay=25", release="a113785",
                c1="a113785 -XX:TieredStopAtLevel=1", hot="a113785 -XX:CompileThresholdScaling=0.25"),
                samples=["replica", "outcome", "ms", "submit", "stream", "read", "inline"],
                revision="a113785",
                jarSha256="679944273399c03f9b5ce7be9b6f9f72d7ec67d9a3d1080d302534bf2483ad06",
                imageId="sha256:0be164b0503534c5ea2f166f23fcb5347eed39f08f915c77a9181f1f1ca8edf8",
                runs=runs, summary=summarize(runs))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--assemble", type=Path, help="directory of isolated phase 19 captures")
    args = parser.parse_args()
    if args.assemble:
        OUT.write_text(json.dumps(assemble(args.assemble), separators=(",", ":"))+"\n", "utf8")
    data = json.loads(OUT.read_text("utf8"))
    computed = summarize(data["runs"])
    if computed != data["summary"]:
        raise SystemExit("Summary does not match raw samples")
    for arm, series in computed.items():
        for mode, row in series.items():
            print(arm, mode, row["outcomes"], row["rps"], row["cvPct"], row["p95ms"],
                  row["appMs"], row["dbMs"])


if __name__ == "__main__":
    main()
