"""Offline reconciliation of client histograms, same-operation timings and DB-clock samples."""
import argparse
from collections import Counter
import gzip
import json
from pathlib import Path
from typing import NamedTuple

from transport_evidence import DOCS, summarize, verify_run

RAW = DOCS / "verification/billing-tail-raw.json.gz"
REPORT = DOCS / "verification/billing-tail.json"
PAGE = DOCS / "billing-tail.html"
BEGIN = '<script id="billingData" type="application/json">'
WAL = {"IO.WALSync", "IO.WALWrite", "LWLock.WALWrite", "IO.WALInitWrite", "IO.WALInitSync"}


class Sample(NamedTuple):
    ms: int
    depth: int
    wait: int
    blocked: int
    phase: str
    event: str
    age: int
    queue: int
    syncs: int
    sync_ms: float
    write_ms: float
    wal_bytes: int
    cpu_us: int
    periods: int
    limited: int
    throttle_us: int


def parse(line):
    a = line.split("|")
    c = dict(pair.split("=") for pair in a[12:])
    return Sample(*map(int, a[:4]), *a[4:6], *map(int, a[6:9]), *map(float, a[9:11]),
                  int(a[11]), *(int(c[k]) for k in
                  ("usage_usec","nr_periods","nr_throttled","throttled_usec")))


def observed(rows):
    # PostgreSQL WAL counters are cluster-wide and updated in batches.
    # No attribution of a single commit or identity to any given request.
    first, last = rows[0], rows[-1]
    peak = max(rows, key=lambda r:r.wait)
    events = Counter(r.event for r in rows if r.depth)
    return dict(samples=len(rows), maxGap=max(b.ms-a.ms for a,b in zip(rows,rows[1:])),
                waiting=sum(events.values()), ownerEvents=dict(events),
                walWhileWaiting=sum(events[e] for e in WAL),
                longWaitEvents=dict(Counter(r.event for r in rows if r.wait>=100)),
                maxDepth=max(r.depth for r in rows), maxBlocked=max(r.blocked for r in rows),
                maxQueue=max(r.queue for r in rows),
                maxWait=peak.wait, at=peak.ms-first.ms, owner=peak.phase, event=peak.event,
                txAge=peak.age, syncs=last.syncs-first.syncs,
                syncMs=round(last.sync_ms-first.sync_ms,3),
                writeMs=round(last.write_ms-first.write_ms,3),
                walBytes=last.wal_bytes-first.wal_bytes,
                periods=last.periods-first.periods, throttled=last.limited-first.limited,
                throttleMs=round((last.throttle_us-first.throttle_us)/1000,3))


def controls(rows):
    groups = []
    for r in rows:
        if r.phase != "pulse":
            continue
        assert r.event == "Timeout.PgSleep"
        if not groups or r.ms-groups[-1][-1].ms > 2000:
            groups.append([])
        groups[-1].append(r)
    return [observed(g) for g in groups]


def audit(entry, jar, image, arm, minutes, control):
    capture, db = entry["capture"], entry["database"]
    verify_run(capture,jar,image,"reuse",0,minutes)
    assert capture["audit"]["gate"] and db["arm"]==arm and db["pulse"] is control
    assert db["invalid"] == db["eventMismatch"] == 0 and db["jar"] == jar
    lo, hi = db["start"], db["end"]
    assert abs((hi-lo)/1000-capture["windows"][-1]["offset"]) < 5
    total = db["total"]
    assert total["n"] == capture["summary"]["success"] == total["paired"]
    for k in ("n","paired","slow","queued","lock_tail","bill_tail"):
        assert total[k] == sum(r[k] for r in db["minutes"])
    times = db["samples"]
    assert total["slow"] == sum(s["total_ms"]>=1500 for s in times)
    assert total["lock_tail"] == sum(s["any_lock_us"]>=500000 for s in times)
    assert total["bill_tail"] == sum(s["bill_us"]>=500000 for s in times)
    for s in times:
        assert lo <= s["start_ms"] <= s["end_ms"] <= hi
        assert s["reserve"] in (0,1) and s["db_us"] >= s["lock_us"] >= 0
        assert s["finish_us"] is None and s["any_lock_us"] >= s["lock_us"]
        assert abs(s["queue_ms"] + s["work_ms"] - s["total_ms"]) < .02
    rows = [parse(line) for line in entry["watch"]]
    assert rows[0].ms <= lo < hi <= rows[-1].ms
    assert all(a.ms < b.ms and all(x<=y for x,y in zip(a[8:],b[8:]))
               for a,b in zip(rows,rows[1:]))
    rows = [r for r in rows if lo <= r.ms <= hi]
    pulses = controls(rows)
    assert len(pulses)==(3 if control else 0)
    if control:
        assert all(g["maxBlocked"] and g["maxWait"]>=300 for g in pulses)
    db_summary = observed(rows)
    # Retain the original denominator. Long gaps may hide additional contention.
    db_summary["coveragePct"] = round(10000*len(rows)/(hi-lo),2)
    return dict(arm=arm, client=summarize([capture]), database=total,
                monitor=db_summary, pulses=pulses)

def details(entry):
    db = entry["database"]
    rows = [parse(line) for line in entry["watch"]]
    start = db["start"]
    # Server minutes end at the DB clock boundary. A trailing fraction may have very few runs.
    windows = []
    for b in db["minutes"]:
        lo = start + (b["minute"]-1)*60000
        part = [r for r in rows if lo <= r.ms < min(lo+60000,db["end"])]
        if len(part) < 2:
            continue
        m = observed(part)
        windows.append([b["minute"], b["n"], b["server_p99"], b["queue_p99"], b["work_p99"],
                        b["lock_p99_us"], b["lock_max_us"], b["slow"], m["maxWait"], m["event"],
                        m["maxQueue"], m["syncMs"], m["throttleMs"], len(part)])
    worst = max((r for r in rows if start<=r.ms<=db["end"]),key=lambda r:r.wait)
    nearby = sorted((r for r in db["samples"] if r["start_ms"]<=worst.ms<=r["end_ms"]),
                    key=lambda r:r["lock_us"],reverse=True)
    trace = [[r.ms-start,r.depth,r.wait,r.blocked,r.queue,r.phase,r.event,r.age,
              round(r.sync_ms-a.sync_ms,3),r.limited-a.limited]
             for a,r in zip(rows,rows[1:]) if abs(r.ms-worst.ms)<=1300]
    examples = [dict(r,start_ms=r["start_ms"]-start,end_ms=r["end_ms"]-start)
                for r in nearby[:4]]
    return dict(minutes=windows, peakAt=worst.ms-start, trace=trace, examples=examples)


def compare_groups(entry):
    db = entry["database"]
    source = json.loads((REPORT.parent/"billing-tail-cohorts.json").read_text("utf8"))
    assert all(source[k] == db[k] for k in ("start","end"))
    groups = source["groups"]
    for stat in [db["total"],*db["minutes"]]:
        parts = [g for g in groups if g["minute"]==stat["minute"]]
        assert sum(g["n"] for g in parts)==stat["n"]
        assert sum(g["n"] for g in parts if g["slow"])==stat["slow"]
    for g in groups:
        assert g["measured"] == g["n"] and g["overlaps"] <= min(g["queue_1s"],g["lock_half"])
        assert g["lock_ms"] <= g["bill_ms"] <= g["total_ms"]
    for total in [g for g in groups if not g["minute"]]:
        subset = [g for g in groups if g["minute"] and g["slow"]==total["slow"]]
        for key in ("n","queue_1s","lock_half","overlaps","total_ms","queue_ms","lock_ms","bill_ms"):
            assert abs(total[key]-sum(g[key] for g in subset))<.05
    worst = max(db["minutes"],key=lambda g:g["server_p99"])["minute"]
    return [g for g in groups if g["minute"] in (0,worst)]


def verify_environment(summary):
    env = json.loads((REPORT.parent/"billing-tail-environment.json").read_text("utf8"))
    assert env["jar"]==summary["jar"] and env["image"]==summary["image"]
    assert {"fsync|on|","synchronous_commit|on|","track_wal_io_timing|on|"} <= set(env["settings"])
    assert len(env["samples"])>=12
    for sample in env["samples"]:
        assert set(sample["metrics"])=={"cw54-a","cw54-b","cw54-pg","cw54-a-fixture","cw54-b-fixture"}


def compare(entries):
    assert len(entries)==8
    first = entries[0]["capture"]
    jar, image = first["jarSha256"], first["audit"]["image"]
    arms = "ABCCBA"
    final = entries[-1]
    target = final["database"]["arm"]
    assert target in "ABC" and len(target)==1
    assert all(a["database"]["end"] < b["database"]["start"] for a,b in zip(entries,entries[1:]))
    control = audit(entries[0],jar,image,"A",1,True)
    trials = [audit(entry,jar,image,k,2,False) for entry,k in zip(entries[1:-1],arms,strict=True)]
    pooled = {arm:summarize([e["capture"] for e in entries[1:-1] if e["database"]["arm"]==arm])
              for arm in "ABC"}
    endurance = audit(final,jar,image,target,65,False)
    windows = [[w["success"],w["p50"],w["p95"],w["p99"]] for w in final["capture"]["windows"]]
    return dict(jar=jar,image=image,control=control,pulseTrace=details(entries[0]),
                trials=trials,pooled=pooled,endurance=endurance,clientMinutes=windows,
                naturalTrace=details(final),initTrace=details(entries[4]),groups=compare_groups(final))


def collect(paths):
    entries = []
    for path in paths:
        capture = json.loads(path.read_text("utf8"))
        db = json.loads(path.with_suffix(".db.json").read_text("utf8"))
        watch = path.with_suffix(".watch").read_text("ascii").splitlines()
        entries.append(dict(capture=capture,database=db,watch=watch))
    return entries


def release_check(jar):
    def load(name):
        return json.loads((REPORT.parent / ("billing-tail-"+name+".json")).read_text("utf8"))

    ramp, trial = load("ramp"), load("release")
    assert ramp["synthetic"] and trial["synthetic"] and not trial["externalTraffic"]
    assert ramp["jarSha256"] == trial["jarSha256"] == jar
    assert ramp["quotaRestored"] and ramp["recovered"]
    for run in ramp["runs"]:
        assert Counter(r["outcome"] for r in run["rows"]) == run["summary"]["outcomes"]
    assert ramp["runs"][-1]["summary"]["outcomes"] == {"ok":1,"429/QPS_LIMIT":7}
    ticket = trial["ticket"]
    assert ticket["sameAgent"] and ticket["sameSuite"] and ticket["distinctReleases"]
    assert ticket["earlyPromotionBlocked"] and ticket["canaryOk"] == 2
    assert ticket["scheduledStatus"] == 400 and ticket["admission"] == "BLOCKED"
    assert trial["chat"]["ciExitCodes"] == [1,1,0] and trial["chat"]["repeatedLive"] == 3
    assert trial["pinnedWorkflow"] and trial["replayPinned"] and trial["bothReady"]
    assert trial["drain"] == [503,200]
    assert trial["independentRollbackDrill"] == "TRIPPED then stable, manual STOP"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pack",nargs=8,type=Path,
                        help="Paths in collection order: pulse A B C C B A endurance")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Do not use -O")
    if args.pack:
        entries = collect(args.pack)
        summary = compare(entries)
        raw = json.dumps(entries,separators=(",",":")).encode()
        with RAW.open("xb") as f:
            f.write(gzip.compress(raw,mtime=0))
        with REPORT.open("x",encoding="utf8",newline="\n") as f:
            f.write(json.dumps(summary,separators=(",",":"))+"\n")
    else:
        entries = json.loads(gzip.decompress(RAW.read_bytes()))
        summary = compare(entries)
        release_check(summary["jar"])
        verify_environment(summary)
        assert summary == json.loads(REPORT.read_text("utf8"))
        embedded = PAGE.read_text("utf8").split(BEGIN)[1].split("</script>")[0]
        assert summary == json.loads(embedded)
    print("Verified pulse, ABCCBA, 65 minutes",summary["endurance"]["client"])


if __name__ == "__main__":
    main()
