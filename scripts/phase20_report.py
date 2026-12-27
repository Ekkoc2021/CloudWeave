"""Offline cross-check for admission experiments. Read-only by default. No credentials needed."""
import json
from pathlib import Path
from saturation_report import aggregate, check

DATA = Path(__file__).resolve().parents[1]/"docs/verification"
ARMS = {
    "before": ("DIRECT", False),
    "ref": ("DIRECT", False),
    "direct": ("DIRECT", True),
    "verify": ("VERIFY", True),
    "control": ("SECOND", False),
    "second": ("SECOND", True),
}


def summarize(arm, data):
    seconds = 3000 if arm == "soak" else 180
    if data["seconds"] != seconds or data["clients"] != 12 or not data["synthetic"]:
        raise ValueError("unexpected workload")
    if (data["qps"], data["rpm"]) != (300, 15000):
        raise ValueError("unexpected admission settings")
    options = data["options"]
    if (options["quotaWindow"], options["compact"]) != ARMS["second" if arm == "soak" else arm]:
        raise ValueError("wrong comparison arm")
    result = check(data)
    if arm == "soak":
        proof = data["windowProof"]
        if (proof["badBuckets"] or proof["mismatchedProjects"] or proof["projects"] != 1
                or proof["buckets"] < 2 or proof["rpm"] <= 0 or proof["tpm"] <= 0
                or proof["rpmDetail"] != proof["rpm"] or proof["tpmDetail"] != proof["tpm"]):
            raise ValueError("last minute differs from the ledger")
    result["firstMinute"] = aggregate(data, 0, 1)
    result["afterFirst"] = aggregate(data, 1, seconds//60)
    for i, w in enumerate(data["windows"], 1):
        if w["db"]["deadlocks"]:
            raise ValueError("database deadlock")
        if abs(w["offset"]-60*i) >= 4:
            raise ValueError("late sampling window")
        if len(w["runtime"]) != 2 or any(v["dbTimeouts"] for v in w["runtime"]):
            raise ValueError("replica missing or connection timeout")
    if data["windows"][-1]["db"]["activeRuns"] != 0:
        raise ValueError("unfinished runs")
    for stage in ("admission", "billing"):
        quartiles = [r for r in data["lockQuartiles"] if r["stage"] == stage]
        if [r["part"] for r in quartiles] != [1, 2, 3, 4]:
            raise ValueError("missing quartile")
        if sum(r["samples"] for r in quartiles) != result["overall"]["success"]:
            raise ValueError("lock sample count differs from workload")
        if any(not 0 <= r["p50_us"] <= r["p95_us"] <= r["p99_us"] for r in quartiles):
            raise ValueError("invalid percentiles")
        result[stage+"P95ms"] = [r["p95_us"]/1000 for r in quartiles]
        tail = data["lockTail"][stage]
        if (not 0 < tail["observations"] <= result["overall"]["success"]
                or not 0 <= tail["p50_us"] <= tail["p95_us"] <= tail["p99_us"]):
            raise ValueError("invalid lock tail")
        result[stage+"TailMs"] = tail["p95_us"]/1000
    return result


def frozen(samples):
    """Check paired RPM/TPM results before calculating lookup percentiles."""
    timings = {}
    decisions = {}
    expected = {"DIRECT", "VERIFY", "SECOND"}
    for row in samples:
        key = row["volume"], row["step"]
        data = row["rpm"], row["tpm"]
        if key in decisions and decisions[key] != data:
            raise ValueError("rolling window disagreement")
        decisions[key] = data
        values = timings.setdefault(str(row["volume"]), {}).setdefault(row["method"], {})
        if (row["step"] in values or row["micros"] < 0
                or not 0 < row["rpm"] <= row["volume"] or not 0 < row["tpm"] <= row["volume"]*10):
            raise ValueError("invalid paired sample")
        values[row["step"]] = row["micros"]
    if set(timings) != {"60", "600", "6000", "18000"}:
        raise ValueError("unexpected volume")
    result = {}
    for volume, arms in timings.items():
        if set(arms) != expected:
            raise ValueError("missing arm")
        result[volume] = {}
        for name, samples in arms.items():
            if set(samples) != set(range(10, 110)):
                raise ValueError("missing trial")
            times = sorted(samples.values())
            result[volume][name] = {"p50us": times[49], "p95us": times[94]}
    return result


def verify():
    micro = json.loads((DATA/"20-windows.json").read_text("utf8"))
    if not micro["synthetic"] or micro["archive"]["archivedRows"] != 60000:
        raise ValueError("expected synthetic archive arm")
    for series in (micro, micro["archive"]):
        if frozen(series["samples"]) != series["summary"]:
            raise ValueError("window benchmark changed")
    arms = json.loads((DATA/"20-performance.json").read_text("utf8"))
    if set(arms) != set(ARMS):
        raise ValueError("incomplete comparison")
    arms["soak"] = json.loads((DATA/"20-saturation.json").read_text("utf8"))
    for key, data in arms.items():
        if key != "before" and any(data[field] != arms["soak"][field]
                                   for field in ("imageId", "jarSha256", "revision")):
            raise ValueError("application image changed")
        result = summarize(key, data)
        if result != data["computed"]:
            raise ValueError("capture summary changed")
        whole, warm = result["overall"], result["afterFirst"]
        print(key, whole["success"], whole["rps"], warm["rps"], warm["p95"],
              warm["appMs"], warm["dbMs"], result["admissionP95ms"])
    print("PASS raw windows, histograms, lock counts, image identity, restoration and terminal proof")


if __name__ == "__main__":
    verify()
