"""Offline inspection and OTLP/JSON export of the local launcher's sanitized trace records."""
import argparse
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import sys
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "deploy/domains/local"))
from trace_sink import safe, templates

MAX_SPANS = 100_000


def read(path):
    routes = templates(ROOT)
    seen, spans = set(), []
    with path.open("rb") as stream:
        for line in iter(lambda: stream.readline(4096), b""):
            if len(line) >= 4096 or len(spans) >= MAX_SPANS:
                raise ValueError("oversized input")
            event = json.loads(line)
            if not safe(event, routes):
                raise ValueError("unapproved record")
            key = event["traceId"], event["spanId"]
            if key in seen or event["spanId"] == event["parent"]:
                raise ValueError("invalid span identity")
            seen.add(key)
            spans.append(event)
    if not spans:
        raise ValueError("empty input")
    return sorted(spans, key=lambda s: s["startMs"])


def correlated(spans):
    """A successful run with HTTP admission, a worker and its own direct model call."""
    admissions = {s["runId"] for s in spans if s["kind"] == "http" and s["runId"]
                  and 200 <= s["status"] < 300 and s["operation"] in (
                      "POST /v1/agents/{agentKey}/runs", "POST /v1/agents/{agentKey}/invoke",
                      "POST /v1/gateway/runs")}
    calls = Counter((s["traceId"], s["parent"]) for s in spans if s["kind"] == "rpc"
                    and s["operation"] in ("model.generate", "model.decide") and s["domain"] == "model"
                    and s["peer"] == "runtime" and s["status"] == 200)
    return {s["runId"] for s in spans if s["kind"] == "worker" and s["domain"] == "runtime"
            and s["status"] == 200 and s["runId"] in admissions and calls[s["traceId"], s["spanId"]]}


def select(spans, trace=None, run=None):
    if run:
        run = str(uuid.UUID(run))
        ids = {s["traceId"] for s in spans if s["runId"] == run}
    elif trace:
        ids = {trace}
    else:
        return spans
    matched = [s for s in spans if s["traceId"] in ids]
    if not matched:
        raise ValueError("no matching trace")
    return matched


def text_attribute(key, value):
    return {"key": key, "value": {"stringValue": value}}


def otlp(spans):
    """Export only recorded parents. A run id relates separate asynchronous traces."""
    grouped = defaultdict(list)
    for item in spans:
        start = item["startMs"] * 1_000_000
        attributes = [text_attribute("cw.kind", item["kind"]), text_attribute("cw.peer", item["peer"]),
                      {"key": "cw.status", "value": {"intValue": str(item["status"])}}]
        if item["runId"]:
            attributes.append(text_attribute("cw.run.id", item["runId"]))
        span = dict(traceId=item["traceId"], spanId=item["spanId"], name=item["operation"],
                    kind=5 if item["kind"] == "worker" else 2, startTimeUnixNano=str(start),
                    endTimeUnixNano=str(start + item["durationUs"] * 1_000),
                    attributes=attributes, status={"code": 2 if item["status"] >= 500 else 0})
        if item["parent"]:
            span["parentSpanId"] = item["parent"]
        grouped[item["domain"]].append(span)
    return {"resourceSpans": [
        {"resource": {"attributes": [text_attribute("service.name", "cw-" + name)]},
         "scopeSpans": [{"scope": {"name": "io.cloudweave.telemetry"}, "spans": values}]}
        for name, values in sorted(grouped.items())]}


def html(spans):
    template = Path(__file__).with_name("timeline.html").read_text(encoding="utf-8")
    data = json.dumps(spans, separators=(",", ":")).replace("<", "\\u003c")
    return template.replace("/*SPANS*/ []", data)


def alerts(spans, rules):
    """Evaluate a bounded local recording. No network, handles or untrusted expressions."""
    if (not isinstance(rules, dict) or set(rules) != {"minimumSpans", "errorPercent", "rejectedPercent", "p95Ms"}
            or type(rules["minimumSpans"]) is not int or not 1 <= rules["minimumSpans"] <= MAX_SPANS
            or not isinstance(rules["p95Ms"], dict)
            or any(type(value) not in (int, float) or not 0 < value <= 100
                   for value in (rules["errorPercent"], rules["rejectedPercent"]))
            or any(type(value) not in (int, float) or not 0 < value <= 86_400_000
                   for value in rules["p95Ms"].values())):
        raise ValueError("invalid alert rules")
    groups = defaultdict(list)
    for s in spans:
        groups[s["domain"], s["kind"], s["operation"]].append(s)
    warnings = []
    checked = 0
    for (domain, kind, op), group in sorted(groups.items()):
        size = len(group)
        if size < rules["minimumSpans"]:
            continue
        checked += 1
        results = {"errorPercent": 100 * sum(s["status"] >= 500 for s in group) / size,
                   "rejectedPercent": 100 * sum(400 <= s["status"] < 500 for s in group) / size}
        limits = rules["p95Ms"]
        timeout = limits.get(op, limits.get(kind))
        if timeout:
            durations = sorted(s["durationUs"] for s in group)
            results["p95Ms"] = durations[math.ceil(size * 0.95) - 1] / 1000
        for key, value in results.items():
            limit = timeout if key == "p95Ms" else rules[key]
            if value >= limit:
                warnings.append(dict(domain=domain, kind=kind, operation=op, count=size,
                                     metric=key, value=round(value, 3), threshold=limit))
    return {"groupsChecked": checked, "groupsBelowMinimum": len(groups) - checked, "alerts": warnings}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("trace_report", type=Path)
    p.add_argument("--html", type=Path, help="New offline timeline file")
    p.add_argument("--otlp", type=Path, help="New OTLP/HTTP JSON payload, no network or secrets")
    p.add_argument("--require-run", action="store_true", help="Require a linked HTTP, worker, model chain")
    p.add_argument("--alerts", type=Path, help="Local full-capture alert thresholds, exit 3 if triggered")
    filters = p.add_mutually_exclusive_group()
    filters.add_argument("--trace", help="Exact 32-character trace ID")
    filters.add_argument("--run", help="Run UUID linking HTTP and worker traces")
    args = p.parse_args()
    try:
        records = select(read(args.trace_report), args.trace, args.run)
        complete = correlated(records)
        print(json.dumps({"spans": len(records), "services": dict(Counter(s["domain"] for s in records)),
                          "correlatedRuns": len(complete),
                          "errors": sum(s["status"] >= 500 for s in records)}))
        if args.require_run and not complete:
            p.error("No successful run with an observed admission, execution and child model call")
        warnings = None
        if args.alerts:
            warnings = alerts(records, json.loads(args.alerts.read_text(encoding="utf-8")))
            print(json.dumps(warnings))
        for target, render in ((args.html, html), (args.otlp, lambda x: json.dumps(otlp(x)))):
            if target:
                with target.open("x", encoding="utf-8") as out:
                    out.write(render(records))
        if warnings and warnings["alerts"]:
            sys.exit(3)
    except (OSError, ValueError, RecursionError) as error:
        p.error(f"Check local input, identifiers and unused output paths ({type(error).__name__})")


if __name__ == "__main__":
    main()
