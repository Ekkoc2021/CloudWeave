"""Test the studies endpoint on a disposable fixture. Optional trials file must be local."""
import json
import sys
import time
from statistics import median

from evaluation_check import Client, local_environment


def main():
    port, tokens = local_environment()
    admin, member, other = [Client(port, t) for t in tokens]
    menu = {m["kind"]: m["example"] for m in admin.call("/studies/modules")}
    member.call("/studies/modules", expect=403)
    member.call("/studies", {}, expect=403)
    admin.call("/studies", dict(kind="UNKNOWN", input={}), expect=400)
    bad = dict(kind="MUTATIONS", input=menu["MUTATIONS"])
    for field in [dict(extra=True), dict(minDetection="1"), dict(defects=[None])]:
        admin.call("/studies", dict(bad, input={**bad["input"], **field}), expect=400)
    items = [dict(kind=k, input=menu[k]) for k in ("MUTATIONS", "FACTS")]
    if len(sys.argv) > 1:
        with open(sys.argv[1], encoding="utf8") as stream:
            ids = json.load(stream)["ids"]
        trial = dict(kind="RELIABILITY", input=menu["RELIABILITY"], jobs=ids[:3])
        other.call("/studies", trial, expect=404)
        admin.call("/studies", dict(trial, jobs=[ids[0]]*3), expect=400)
        admin.call("/studies", dict(trial, jobs=[*ids[:2], ids[3]]), expect=409)
        items.append(trial)
    hist = set()
    for payload in items:
        response = admin.call("/studies", payload)
        hist.add(response["id"])
        assert response["advisoryOnly"]
        outcome = response["assessment"]
        if payload["kind"] != "RELIABILITY":
            assert outcome["passed"] == (payload["kind"] == "MUTATIONS")
        print(payload["kind"], outcome["passed"], outcome["metrics"])
    measurements = {p["kind"]: [] for p in items}
    for i in range(12):
        for payload in items[i % len(items):] + items[:i % len(items)]:
            start = time.perf_counter_ns()
            admin.call("/studies", payload)
            measurements[payload["kind"]].append(round((time.perf_counter_ns()-start)/1e6, 3))
    for name, times in measurements.items():
        print(name, "median ms", round(median(times), 3), "samples", times)
    assert hist.issubset({v["id"] for v in admin.call("/studies")})
    assert hist.isdisjoint({v["id"] for v in other.call("/studies")})
    print("PASS role, schema, examples, summary and history isolation")


if __name__ == "__main__":
    main()
