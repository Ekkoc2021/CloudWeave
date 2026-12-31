"""Offline migration inventory. Default check never changes the approved baseline."""

from argparse import ArgumentParser
from collections import Counter
import csv
from dataclasses import dataclass
from html import escape
import io
import json
import sys

from inventory import ROOT, read, scan


DIRECTORY = ROOT / "scripts/migration"
LEDGER = DIRECTORY / "ownership.tsv"
BASELINE = DIRECTORY / "sources.json"
REPORT = ROOT / "docs/architecture/migration/index.html"
SERVICES = ("iam", "studio", "runtime", "model", "knowledge", "tool", "evaluation")
KINDS = {"API": "OpenAPI", "PAGE": "页面", "TABLE": "表", "JOB": "调度"}
REVIEW = ("待定", "跨域", "单域")


@dataclass(frozen=True)
class Decision:
    owners: tuple
    risk: str
    note: str


def parse_ledger(text):
    lines = csv.reader(io.StringIO(text), delimiter="\t")
    if next(lines, []) != ["resource", "owner", "review", "check"]:
        raise ValueError("Unexpected ownership.tsv header")
    ledger = {}
    for key, service, risk, note in lines:
        owners = tuple(service.split("+"))
        if key in ledger:
            raise ValueError(f"Duplicate decision: {key}")
        if len(set(owners)) != len(owners) or set(owners) - set(SERVICES):
            raise ValueError(f"Unexpected owner: {key}")
        if risk not in REVIEW or not note.strip():
            raise ValueError(f"Incomplete review: {key}")
        if len(owners) > 1 and (risk == "单域" or not key.startswith(("TABLE ", "JOB "))):
            raise ValueError(f"Needs one responsible service: {key}")
        ledger[key] = Decision(owners, risk, note)
    return ledger


def check(inventory, ledger):
    missing = set(ledger) - set(inventory.items)
    extra = set(inventory.items) - set(ledger)
    if missing or extra:
        raise ValueError(f"Removed: {sorted(missing)}. Unassigned: {sorted(extra)}")
    links = {}
    for key, item in inventory.items.items():
        if item.kind != "TABLE":
            continue
        for table in sorted(item.references):
            other = "TABLE " + table
            if other not in ledger:
                raise ValueError(f"Missing FK target: {key} -> {table}")
            if ledger[other].owners != ledger[key].owners:
                if ledger[key].risk == "单域":
                    raise ValueError(f"Unmarked cross-service FK: {key} -> {table}")
                links.setdefault(key, []).append(table)
    return links


def signature(inventory):
    # OpenAPI hashes include components, schemas, security and responses. No examples are copied.
    return {
        **inventory.checksums,
        "scheduled": {k: v.title for k, v in inventory.items.items() if v.kind == "JOB"},
        "mvc": {k: v.origin for k, v in inventory.items.items() if v.kind in {"API", "PAGE"}},
    }


def verify_sources(actual, pinned):
    if actual != pinned:
        changed = sorted(k for k in set(actual) | set(pinned) if actual.get(k) != pinned.get(k))
        raise ValueError("Review changed contracts, DDL or bindings: " + ", ".join(changed))


def options(entries):
    return "".join(f'<option value="{k}">{label}</option>' for k, label in entries)


def render(inventory, ledger, links):
    totals = Counter(item.kind for item in inventory.items.values())
    risks = Counter(decision.risk for decision in ledger.values())
    fields = {
        "count": len(ledger), "fk": sum(map(len, links.values())), "undecided": risks["待定"],
        "cross": risks["跨域"], "local": risks["单域"],
        "kinds": options((k, f"{v} · {totals[k]}") for k, v in KINDS.items()),
        "services": options((service, "cw-" + service) for service in SERVICES),
        "risks": options((r, f"{r} · {risks[r]}") for r in REVIEW),
        "totals": "　·　".join(f"{totals[k]} {v}" for k, v in KINDS.items()),
    }
    rows = []
    for key in sorted(ledger, key=lambda k: (REVIEW.index(ledger[k].risk), k)):
        entry, item = ledger[key], inventory.items[key]
        title = escape(item.title)
        owners = "".join(f"<span>cw-{owner}</span>" for owner in entry.owners)
        dependencies = ""
        if key in links:
            dependencies = "<small>跨域外键 → " + escape("、".join(links[key])) + "</small>"
        rows.append(
            f'<tr data-kind="{item.kind}" data-owner="{" ".join(entry.owners)}" data-risk="{entry.risk}">'
            f'<td><b>{KINDS[item.kind]}</b></td><td><code>{escape(key)}</code>{title}'
            f'<small>{escape(item.origin)}</small></td><td>{owners}</td>'
            f'<td><em>{entry.risk}</em>{escape(entry.note)}{dependencies}</td></tr>'
        )
    fields["rows"] = "\n".join(rows)
    template = read(DIRECTORY / "report.html.in")
    for key, value in fields.items():
        template = template.replace("[[" + key + "]]", str(value))
    return template


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--write-report", action="store_true", help="Rebuild HTML after reviewing ownership")
    parser.add_argument("--show-sources", action="store_true", help="Print candidate JSON for explicit review")
    args = parser.parse_args()
    inventory = scan()
    ledger = parse_ledger(read(LEDGER))
    links = check(inventory, ledger)
    snapshot = signature(inventory)
    if args.show_sources:
        print(json.dumps(snapshot, ensure_ascii=False, sort_keys=True, indent=2))
        return
    verify_sources(snapshot, json.loads(read(BASELINE)))
    html = render(inventory, ledger, links)
    if args.write_report:
        REPORT.parent.mkdir(parents=True, exist_ok=True)
        REPORT.write_text(html, encoding="utf-8", newline="\n")
    elif html != read(REPORT):
        raise ValueError("Stale report. Review ownership and run with --write-report")
    print(f"Legacy inventory: {dict(Counter(v.kind for v in inventory.items.values()))}")
    print(f"Decisions: {dict(Counter(d.risk for d in ledger.values()))}. "
          f"Cross-service FK pairs: {sum(map(len, links.values()))}.")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, ValueError, OSError) as exc:
        sys.exit(f"Migration inventory rejected: {exc}")
