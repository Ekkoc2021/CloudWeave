"""Audit a synthetic gateway log. Only canonical templates and aggregate counts are exported.

The local test format uses '$request_id $request_method $uri $status upstream=$upstream_addr '
'time=$request_time upstream_time=$upstream_response_time'. Default deployment logs omit URI.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import sys

from generate import DOMAINS, ROOT

sys.path.insert(0, str(ROOT / "scripts/acceptance"))
from route_coverage import expression, inventory  # shared route inventory and placeholder semantics

LINE = re.compile(
    r"^[0-9a-f]{32} ([A-Z]+) (/.*) ([1-5][0-9]{2}) upstream=(.+?) time=[0-9.]+ upstream_time=.+$"
)
HOME = re.compile(r"^(?:GET|HEAD) /(?:apps/[^/]+|index[.]html|[a-z0-9-]+[.](?:css|js|mjs))?$")


def summarize(path, start_line=1, end_line=None, base=58901):
    if start_line < 1 or (end_line is not None and end_line < start_line):
        raise ValueError("Use 1-based inclusive line numbers, with end >= start")
    addresses = {f"127.0.0.1:{base+i}": domain for i, domain in enumerate(DOMAINS)}
    owners = dict(inventory())
    matchers = [(expression(key), key) for key in sorted(owners, key=lambda k: k.count("{"))]
    counts = {key: Counter() for key in owners}
    failures, errors, statuses = [], [], Counter()
    last = start_line - 1

    with path.open(encoding="utf-8", errors="replace") as log:
        for line_no, line in enumerate(log, 1):
            if line_no < start_line:
                continue
            if end_line is not None and line_no > end_line:
                break
            last = line_no
            match = LINE.fullmatch(line.rstrip("\r\n"))
            if not match:
                errors.append({"line": line_no, "issue": "unknown log format"})
                continue
            method, uri, status, upstream = match.groups()
            statuses[status] += 1
            queryless = uri.partition("?")[0]
            request = method + " " + queryless
            lookup = "GET " + queryless if method == "HEAD" else request
            route = next((key for pattern, key in matchers if pattern.fullmatch(lookup)), None)
            expected = owners.get(route) or ("studio" if HOME.fullmatch(request) else None)
            actual = addresses.get(upstream, "none" if upstream == "-" else "unknown")
            row = {"line": line_no, "route": route or "non-api", "status": status,
                   "expected": expected, "actual": actual}
            if status.startswith("5"):
                failures.append(row)

            if ", " in upstream or " : " in upstream:
                errors.append(dict(row, issue="multiple upstreams"))
            elif actual == "none":
                if expected is not None or status.startswith("2"):
                    errors.append(dict(row, issue="missing upstream"))
            elif actual != expected:
                errors.append(dict(row, issue="unexpected upstream"))
            elif route and method != "HEAD":
                counts[route][status] += 1

    rows = [{"route": route, "owner": owners[route], "responses": dict(sorted(c.items()))}
            for route, c in counts.items()]
    return {
        "firstLine": start_line, "lastLine": last, "lines": last - start_line + 1,
        "total": len(rows), "observed": sum(bool(c) for c in counts.values()),
        "success": sum(any(k.startswith("2") for k in c) for c in counts.values()),
        "statuses": dict(sorted(statuses.items())), "routingErrors": errors,
        "serverErrors": failures, "routes": rows,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    parser.add_argument("--start-line", type=int, default=1)
    parser.add_argument("--end-line", type=int)
    parser.add_argument("--http-base", type=int, default=58901)
    parser.add_argument("--require-all", action="store_true", help="fail if any target was not reached")
    parser.add_argument("--require-2xx", action="store_true", help="fail if any route lacks a 2xx response")
    parser.add_argument("--output", type=Path, help="write a sanitized report, print summary only")
    args = parser.parse_args()
    data = summarize(args.log, args.start_line, args.end_line, args.http_base)
    if args.output:
        if args.output.resolve() == args.log.resolve():
            parser.error("output path must differ from the input log")
        args.output.write_bytes((json.dumps(data, indent=2) + "\n").encode())
        data.pop("routes")
    print(json.dumps(data, indent=2))
    invalid_range = args.end_line is not None and data["lastLine"] != args.end_line
    if (invalid_range or data["lines"] == 0 or data["routingErrors"] or data["serverErrors"]
            or (args.require_all and data["observed"] != data["total"])
            or (args.require_2xx and data["success"] != data["total"])):
        sys.exit(1)
