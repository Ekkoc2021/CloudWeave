"""Summarize sanitized Nginx evidence, without retaining paths, credentials or query strings.
Format: <request-id> <method> <uri> <status> upstream=... . A 2xx is reachability, not correctness.
"""
import argparse
import collections
import csv
import json
import re
from pathlib import Path

INVENTORY = Path(__file__).resolve().parents[1] / "migration" / "ownership.tsv"


def inventory():
    with INVENTORY.open(encoding="utf-8-sig") as rows:
        for row in csv.DictReader(rows, delimiter="\t"):
            route = row["resource"]
            if re.match(r"^(GET|PUT|POST|PATCH|DELETE) /", route):
                yield route, row["owner"]


def expression(route):
    parts = re.split(r"(\{[^}]+})", route)
    return re.compile("".join("[^/]+" if i % 2 else re.escape(p) for i, p in enumerate(parts)))


def summarize(files):
    owners = dict(inventory())
    routes = collections.defaultdict(list)
    for route in sorted(owners, key=lambda r: r.count("{")):
        routes[route.split()[0]].append((expression(route), route))
    stats = {key: collections.Counter() for key in owners}
    for path in files:
        with path.open(encoding="utf-8", errors="replace") as log:
            for line in log:
                parts = line.split()
                if len(parts) < 4 or not re.fullmatch("[1-5][0-9]{2}", parts[3]):
                    continue
                _, method, uri, status = parts[:4]
                request = method + " " + uri.partition("?")[0]
                for pattern, route in routes.get(method, ()):
                    if pattern.fullmatch(request):
                        stats[route][status[0] + "xx"] += 1
                        break
    return [{"route": k, "owner": owners[k], "responses": dict(sorted(v.items()))}
            for k, v in stats.items()]


def report(data):
    return dict(total=len(data), observed=sum(bool(r["responses"]) for r in data),
                success=sum("2xx" in r["responses"] for r in data), routes=data)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path)
    args = parser.parse_args()
    print(json.dumps(report(summarize(args.logs)), ensure_ascii=False, indent=2))
