"""Compare declared permissions, distributed artifacts and residual SQL references.

Static name matching is conservative. It cannot detect dynamically assembled SQL,
row-level authorization, functions, triggers or indirect calls through shared code.
"""
import argparse
import csv
from pathlib import Path
import json
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
DOMAINS = ("iam", "studio", "runtime", "model", "knowledge", "tool", "evaluation")
MANIFEST = ROOT / "deploy/domains/database/access.tsv"
BUDGET = Path(__file__).with_name("isolation.json")


def snapshot():
    with MANIFEST.open(encoding="utf-8-sig") as stream:
        rows = {row["table"]: row for row in csv.DictReader(stream, delimiter="\t")}
    if len(rows) != 82 or {r["home"] for r in rows.values()} != set(DOMAINS):
        raise ValueError("Review changed owner manifest")
    grants = {domain: {table: row[domain] for table, row in sorted(rows.items())
                       if domain != row["home"] and row[domain] != "-"} for domain in DOMAINS}
    refs = {}
    for domain in DOMAINS:
        folder = ROOT / "services" / domain / "src"
        for source in sorted(folder.glob("*/java/**/*.java")):
            if source.relative_to(folder).parts[0] not in {"business", "main"}:
                continue
            sql = source.read_text(encoding="utf8")
            names = set(re.findall(r"\bcw_[a-z0-9_]+\b", sql))
            foreign = sorted(t for t in names & rows.keys() if rows[t]["home"] != domain)
            if foreign:
                refs[source.relative_to(ROOT).as_posix()] = foreign
    shared = sorted(p.relative_to(ROOT).as_posix() for module in ("transaction-bridge", "execution-plans", "release-gate")
                    for p in (ROOT / "cloudweave-common" / module).glob("src/main/java/**/*.java"))
    return {"grants": grants, "references": refs, "shared": shared}


def check(report, approved, strict=False):
    if "S" in report["grants"]["evaluation"].get("cw_event", ""):
        raise ValueError("Evaluation may not read Runtime events")
    if strict and (any(report["grants"].values()) or report["references"] or report["shared"]):
        raise ValueError("Full independence blocked by residual grants, direct references or shared implementations")
    if report != approved:
        raise ValueError("Isolation inventory changed. Review --show before updating the baseline")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--show", action="store_true")
    parser.add_argument("--strict", action="store_true", help="Require full independence")
    args = parser.parse_args()
    report = snapshot()
    if args.show:
        print(json.dumps(report, indent=2, sort_keys=True))
        return
    print("Cross-owner grants:", {name: len(items) for name, items in report["grants"].items()})
    print("Service files mentioning a foreign table:", len(report["references"]))
    print("Shared implementation sources:", len(report["shared"]))
    check(report, json.loads(BUDGET.read_text(encoding="utf8")), args.strict)


if __name__ == "__main__":
    try:
        main()
    except ValueError as problem:
        sys.exit(str(problem))
