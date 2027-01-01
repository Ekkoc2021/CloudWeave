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

# The original checks detect services, annotations and SQL. The following
# decisions were implemented by ordinary Java methods with no framework markers.
DECISIONS = {
    "GuardPolicy.java": {"allow", "inspect", "signal", "disabled"},
    "FlowDefinition.java": {"authorize", "routes"},
    "Actor.java": {"canReview", "requireToolReviewer"},
    "ReservationStore.java": {"recoveryBatch", "requestRelease", "markReady"},
}


def misplaced_decision(name, text):
    methods = DECISIONS.get(name, set())
    return any(re.search(r"\b" + method + r"\s*\(", text) for method in methods)


def shared_implementation(text, contract=False):
    """Ports and value objects cannot start components, own a transaction or open a data source."""
    if re.search(r"@(?:[\w.]+\.)?(?:RestController|Controller|Service|Repository)\b", text):
        return True
    if not contract:
        return False
    return bool(re.search(
        r"@(?:[\w.]+\.)?(?:Component|Configuration|Bean|Transactional|Scheduled|Mapper|DubboService)\b"
        r"|\b(?:java\.sql|javax\.sql|jakarta\.persistence|org\.springframework\.(?:jdbc|transaction|data)"
        r"|org\.apache\.ibatis|com\.baomidou\.mybatisplus|org\.jooq|org\.hibernate)\.",
        text))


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
            if source.relative_to(folder).parts[0] not in {"business", "main", "tcc"}:
                continue
            sql = source.read_text(encoding="utf8")
            names = set(re.findall(r"\bcw_[a-z0-9_]+\b", sql))
            foreign = sorted(t for t in names & rows.keys() if rows[t]["home"] != domain)
            if foreign:
                refs[source.relative_to(ROOT).as_posix()] = foreign
    shared = sorted(p.relative_to(ROOT).as_posix() for module in ("transaction-bridge", "execution-plans", "release-gate")
                    for p in (ROOT / "cloudweave-common" / module).glob("src/main/java/**/*.java"))
    # Inspect new locations too. Shared infrastructure may inspect a login's privileges,
    # but it may not read or mutate an owner's rows or expose a business controller.
    with (BUDGET.parent / "ownership.tsv").open(encoding="utf-8-sig") as stream:
        ledger = {r["resource"][6:]: r["owner"] for r in csv.DictReader(stream, delimiter="\t")
                  if r["resource"].startswith("TABLE ")}
    if ledger != {name: item["home"] for name, item in rows.items()}:
        raise ValueError("Table owner must be unique and agree with the reviewed ledger")
    for folder in ("contracts", "cloudweave-common", "services/domain-boot", "services/reservation"):
        for source in sorted((ROOT / folder).glob("**/src/*/java/**/*.java")):
            if source.relative_to(ROOT).parts[source.relative_to(ROOT).parts.index("src") + 1] not in {"main", "http", "business", "tcc"}:
                continue
            text = source.read_text(encoding="utf8")
            relative = source.relative_to(ROOT).as_posix()
            if (shared_implementation(text, contract=folder == "contracts")
                    or misplaced_decision(source.name, text)):
                if relative not in shared:
                    shared.append(relative)
            names = set(re.findall(r"\b(?:from|join|update|into|truncate|using)\s+(?:\w+\.)?(cw_\w+)\b",
                                   text.lower()))
            if names & rows.keys():
                refs[relative] = sorted(names & rows.keys())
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
