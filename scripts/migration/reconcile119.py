"""Reconcile every frozen stage-112 finding against the current owners. No credentials or server needed."""
import argparse
import csv
from collections import defaultdict
from pathlib import Path
import io

import isolation

ROOT = isolation.ROOT
OLD = ROOT / "docs/verification/112"
NEW = ROOT / "docs/verification/119"


def rows(file):
    with file.open(encoding="utf-8-sig") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def publish(name, data, write):
    buffer = io.StringIO()
    writer = csv.DictWriter(buffer, list(data[0]), delimiter="\t", lineterminator="\n")
    writer.writeheader()
    writer.writerows(data)
    path = NEW / name
    if write:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(buffer.getvalue(), encoding="utf8", newline="\n")
    if path.read_text(encoding="utf8") != buffer.getvalue():
        raise ValueError(f"Changed disposition: {path.name}")
    print(f"{len(data)} verified: {path.name}")


def reconcile(write=False):
    inventory = isolation.snapshot()
    if inventory["shared"] or inventory["references"] or any(inventory["grants"].values()):
        raise ValueError("Residual implementations, SQL or grants")
    current = {r["table"]: r for r in rows(isolation.MANIFEST)}
    moved, access, queries = [], [], []
    names = defaultdict(list)
    for root, category in (("contracts/business-types/src/main", "contract"),
                           ("services/domain-boot/src/http", "technical"),
                           *((f"services/{d}/src/business", d) for d in isolation.DOMAINS)):
        for file in (ROOT / root / "java").rglob("*.java"):
            names[file.name].append((file.relative_to(ROOT).as_posix(), category))
    for row in rows(OLD / "shared.tsv"):
        old = row["source"]
        (path, owner), = names[Path(old).name]
        moved.append(dict(source=old, proposed=row["target"], actual=owner, destination=path))
    for row in rows(OLD / "grants.tsv"):
        home = current[row["table"]]["home"]
        right = current[row["table"]][row["consumer"]]
        if home != row["consumer"] and right != "-":
            raise ValueError(f"Unexpected grant on {row['table']}")
        access.append(dict(consumer=row["consumer"], table=row["table"], previous=row["old_grant"],
                           original_owner=row["owner"], current_owner=home, current=right,
                           disposition="ownership transferred" if home == row["consumer"] else "revoked"))
    ports = {
        "ProbeService": "ActiveProbes", "SelectionSnapshots": "UsageEvidence",
        "Delegations": "GrantCatalog", "InboxStore": "GrantCatalog",
        "TailApi": "UsageData", "RuntimeEvidence": "UsageData",
        "FlowSchedules": "cw_flow_access", "CandidateQuery": "LearningRuns",
        "Experience": "query.learning().overlaps", "SkillFeedback": "LearningRuns",
    }
    for row in rows(OLD / "sql.tsv"):
        source = ROOT / row["source"]
        target = ports[source.stem]
        text = source.read_text(encoding="utf8")
        if row["foreign_table"] in text or target not in text:
            raise ValueError(f"Cross-domain reference: {source}")
        queries.append({**row, "replacement": target})
    counts = (len(set(r["source"] for r in moved)), len(set((r["consumer"], r["table"]) for r in access)),
              len(set(r["source"] for r in queries)), len(queries))
    if counts != (156, 167, 10, 11):
        raise ValueError(f"Missing finding or duplicate: {counts}")
    for name, data in (("shared.tsv", moved), ("grants.tsv", access), ("sql.tsv", queries)):
        publish(name, data, write)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--write", action="store_true", help="Produce review tables after strict checks")
    reconcile(cli.parse_args().write)
