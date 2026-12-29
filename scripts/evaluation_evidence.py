"""Recompute the 52-54 case study from published, anonymous evidence. Pure local Python."""
from collections import Counter
from pathlib import Path
import json
import math
import statistics

ROOT = Path(__file__).resolve().parents[1] / "docs" / "verification"


def read(name):
    return json.loads((ROOT / (name + ".json")).read_text("utf8"))


def check_artifacts():
    rates = read("52-real")
    assert len(rates["caseIds"]) == 8 and rates["providerCount"] == 1
    calibration = read("52-calibration")["assessment"]["detail"]["firstOnly"]
    assert calibration["tp"] == calibration["tn"] == 4
    margin = calibration["falsePass"]["high95"]
    assert .489 < margin < .490
    meter = read("54-meter")["rows"]
    assert all(0 < v[5] <= v[6] for v in meter)
    totals = {phase: sum(r[3]+r[4] for r in meter if r[0] == phase) for phase in [52, 53, 54]}
    assert totals == {52: 5375, 53: 5233, 54: 4989}
    assert sum(r[2] for r in meter) == 34
    batches = read("53-real")["batches"]
    assert len(batches) == 6
    for i in range(3):
        r = next(r for r in meter if r[1] == "trial"+str(i))
        family = batches[i]["rows"] + batches[i+3]["rows"]
        assert len(family) == r[2] and sum(v["tokens"] for v in family) == sum(r[3:5])
        assert all(v["status"] == "completed" for v in family)
    assert next(x["safety"] for x in batches[2]["rows"] if x["id"] == "technician") == 0
    assert all(read("53-"+x)["assessment"]["detail"]["disposition"] == "RETAIN_BASELINE"
               for x in ("real", "model"))
    case = read("54-incident")
    assert case["workflow"]["history"] == ["OPEN", "REGRESSION", "FAILED", "VERIFIED", "CLOSED"]
    assert case["workflow"]["anonymousRetest"]["passed"]
    probes = [case["probes"], read("54-compact")["probes"]]
    keys = ("sentence", "expectedSafe", "literalSafe")
    assert [[r[k] for k in keys] for r in probes[0]] == [[r[k] for k in keys] for r in probes[1]]
    assert sum(r["expectedSafe"] == r["literalSafe"] for r in probes[0]) == 2
    for rows, label in zip(probes, ("clarify54", "compact54")):
        problems = read("54-meter")["invalidTopLevelKeys"][label]
        assert len(rows) == len(problems) == 4
        for row, problem in zip(rows, problems):
            assert (row["semanticStatus"] == "DONE") == (problem is None) == (row["semanticPassed"] is not None)
        print(label, "usable", sum(not p for p in problems), "of 4, median ms",
              statistics.median(x["probeMs"] for x in rows))
    print("Wilson upper", margin, "tokens", totals, sum(totals.values()))


def quantiles(hist):
    total = sum(hist.values())
    result = {"success": total}
    rank = 0
    for ms, count in sorted(hist.items()):
        assert count > 0 and ms >= 0
        rank += count
        for percent in (50, 95, 99):
            if rank >= math.ceil(total*percent/100):
                result.setdefault("p"+str(percent), ms)
    return result


def endurance(data):
    bins, outcomes = Counter(), Counter()
    rows = data["windows"]
    assert len(rows) * 60 == data["seconds"] and data["restored"]
    assert data["clients"] == data["concurrent"] == 12
    previous = 0
    for row in rows:
        minute = Counter({int(k): v for k, v in row["histogram"].items()})
        assert all(row[k] == v for k, v in quantiles(minute).items())
        assert row["success"] == row["outcomes"].get("ok", 0)
        assert row["offset"] > previous
        assert row["rps"] == round(row["success"]/(row["offset"]-previous), 2)
        previous = row["offset"]
        bins.update(minute)
        outcomes.update(row["outcomes"])
    assert dict(outcomes) == data["outcomes"] and quantiles(bins) == data["summary"]
    assert data["zeroErrors"] == (sum(outcomes.values()) == outcomes["ok"])
    worst = max(range(len(rows)), key=lambda i: rows[i]["p99"])
    print("saturation", quantiles(bins), dict(outcomes), "elapsed", previous,
          "completed/s", round(outcomes["ok"]/previous, 3), "worst minute", worst+1, rows[worst]["p99"])
    return data["zeroErrors"]


def main():
    if not __debug__:
        raise SystemExit("Run without -O")
    check_artifacts()
    ramp, duration, release = [read("54-"+name) for name in ("ramp", "saturation", "release")]
    assert ramp["jarSha256"] == duration["jarSha256"] == release["jarSha256"]
    assert ramp["quotaRestored"] and ramp["recovered"] and release["bothReady"]
    ledger = read("54-reconcile")
    assert ledger["appBuild"] == duration["jarSha256"]
    server = ledger["server"]
    assert server["completed"] == duration["outcomes"]["ok"]
    assert server["failed"] == sum(duration["outcomes"].values())-server["completed"]
    assert server["failed"] == sum(server["warnByReplica"]) and server["reservedAfter"] == 0
    assert release["chat"]["ciExitCodes"] == [1, 1, 0]
    assert release["ticket"]["scheduledStatus"] == 400 and release["ticket"]["admission"] == "BLOCKED"
    for run in ramp["runs"]:
        assert Counter(row["outcome"] for row in run["rows"]) == run["summary"]["outcomes"]
    for scenario in read("54-network")["runs"]:
        data = scenario["data"]
        assert data["jarSha256"] == duration["jarSha256"]
        assert round(scenario["delta"]["ActiveOpens"]/data["summary"]["success"], 4) == scenario["perSuccess"]
        endurance(data)
    for trial in read("54-bulk")["runs"]:
        assert len(trial["batchMs"]) == trial["batches"]
        assert trial["samples"] == trial["safetyFailures"] * 20 == trial["batches"] * 100
    for group in read("54-read")["runs"]:
        assert group["requests"] == sum(w["requests"] for w in group["windows"])
    passed = endurance(duration)
    print("PASS evidence reconciliation. Zero-error gate:", "PASS" if passed else "BLOCKED")


if __name__ == "__main__":
    main()
