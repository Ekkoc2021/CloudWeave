"""Reconcile sanitized local observations against the current inventory, without starting services."""
from collections import Counter
from pathlib import Path
import csv
import json
from inventory_history import owners_before_domain_split

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = ROOT / "docs/verification/111"


def load(name):
    return json.loads((EVIDENCE / f"{name}.json").read_text(encoding="utf8"))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def main():
    with (ROOT / "scripts/migration/ownership.tsv").open(encoding="utf-8-sig") as source:
        expected = {item["resource"]: item["owner"] for item in csv.DictReader(source, delimiter="\t")
                    if item["resource"].split()[0] in {"GET", "PUT", "POST", "DELETE", "PATCH"}}
    expected = owners_before_domain_split(expected)
    ops = load("operations")
    require(ops.keys() == expected.keys() and len(ops) == 218, "Operation inventory changed")
    iam = load("iam")
    for key, row in ops.items():
        require(row["owner"] == expected[key], f"Wrong owner of {key}")
        require(any(200 <= int(s) < 300 and n > 0 for s, n in row["http"].items()), f"No success for {key}")
        if row["source"] == "direct-iam":
            require(expected[key] == "iam" and iam["operations"][key] == row["http"], f"Bad IAM source: {key}")
    sources = Counter(v["source"] for v in ops.values())
    require(sources == {"direct-iam": 17, "local-services": 201}, "Evidence source changed")
    before, after = load("evaluation-before"), load("evaluation-final")
    require({k for k, ok in before["checks"].items() if not ok} == {"contract", "probe", "pui"},
            "Missing original regressions")
    require(after["passed"] and not after["missing"] and len(after["routes"]) == 39
            and len(after["checks"]) == 23 and all(after["checks"].values()), "Incomplete evaluation coverage")
    require(not any(s.startswith("5") and n > 0 for s, n in after["statuses"].items()), "Unexpected evaluation 5xx")
    checks = load("checks")
    require(len(checks["all4"]) == 29 and all(r["exit"] == 0 for group in checks.values() for r in group),
            "Incomplete functional checks")
    recheck = load("recheck")
    ledger = recheck["ledger"]
    require(ledger["runs"] == ledger["batches"] == ledger["pairedReleased"] + ledger["pairedCancelled"]
            and ledger["pairedCancelled"] > 0, "Unpaired reservations")
    for key in ("active", "pending", "mismatch", "missingRun", "missingModel", "missingRuntime", "activeAfterTerminal"):
        require(ledger[key] == 0, f"Unexpected ledger state: {key}")
    require(len(set(recheck["tickets"])) == 3 and "pointers=0 bodies=0 pending=0" in recheck["online"][1],
            "Recheck incomplete")
    signals = load("telemetry")
    require(all(row["correlatedRuns"] > 0 and row["dropped"] == 0 for row in signals.values()),
            "Broken correlation")
    require(signals["4"]["calls"]["evaluation -> runtime / runtime.capture"] > 0, "Missing remote capture")
    page = (ROOT / "docs/architecture/111-verification.html").read_text(encoding="utf8")
    embedded = json.loads(page.split("const operations=", 1)[1].split(";\nconst byId", 1)[0])
    require(ops == embedded, "Refresh the offline table")
    print(f"Recorded multi-round successes: {dict(sources)}. Evaluation 23/23, 39 routes.")
    print(f'Checked {ledger["runs"]} reservation pairs before the last UI replay. No new requests made.')


if __name__ == "__main__":
    main()
