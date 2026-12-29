"""Private stage-54 lab only. Reconcile DB, typed JVM failures, fake downstream receipts and counters."""
from collections import Counter
import http.client
import json
from pathlib import Path
import re
import subprocess
import sys
import time

import rehearsal
from launch_lab import digest, guard, record

SLOTS = ("a", "b")
EVENT = re.compile(r"http_tool_unavailable run=([a-f0-9-]{36}) call=([a-f0-9-]{36}) "
                   r"mode=(SHARED|ISOLATED) reason=([A-Z_]+) status=(\d+) headersMs=(-?\d+) elapsedMs=(\d+)")
TCP = """
import json
d = {}
for p in ('/proc/net/netstat','/proc/net/snmp'):
    lines = open(p).read().splitlines()
    for header,values in zip(lines[::2],lines[1::2]):
        if header.startswith(('TcpExt:', 'Tcp:')):
            d.update({k:int(v) for k,v in zip(header.split(),values.split())
                      if k in {'ActiveOpens','EstabResets','ListenOverflows','ListenDrops',
                               'TCPTimeouts','TCPAbortOnData','OutRsts','RetransSegs'}})
print(json.dumps(d))
"""


def check_pair(docker, image):
    guard()
    assert rehearsal.FINAL and rehearsal.PREFIX == "cw54"
    owned = docker("ps", "--filter", "label="+rehearsal.LABEL, "--format", "{{.Names}}", show=False)
    assert set(owned.splitlines()) == {"cw54-pg","cw54-a","cw54-b","cw54-a-fixture","cw54-b-fixture"}
    for slot in SLOTS:
        assert docker("inspect", "-f", "{{.Image}}", "cw54-"+slot, show=False) == image


def sql(docker, query):
    return docker("exec", "cw54-pg", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                  "-U", "cloudweave", "-c", "begin read only;"+query+";commit", show=False)


def counters(docker):
    values = Counter()
    for slot in SLOTS:
        values.update(json.loads(docker("exec", "cw54-"+slot+"-fixture", "python", "-IB", "-c",
                                        TCP, show=False)))
    for name in ("a","b","pg","a-fixture","b-fixture"):
        raw = docker("exec", "cw54-"+name, "cat", "/sys/fs/cgroup/cpu.stat", show=False)
        values["cpuMicros-"+name] = int(dict(row.split() for row in raw.splitlines())["usage_usec"])
    return values


def receipts(slot, ids=None):
    conn = http.client.HTTPConnection("127.0.0.1", 18196+SLOTS.index(slot), timeout=10)
    try:
        conn.request("GET" if ids is None else "POST", "/receipts",
                     None if ids is None else json.dumps(ids))
        response = conn.getresponse()
        assert response.status == 200
        return json.loads(response.read())
    finally:
        conn.close()


def ready_receipts(slot):
    # A container can be running before its private counter is listening. Never replay a tool.
    for i in range(20):
        try:
            return receipts(slot)
        except (OSError, http.client.HTTPException):
            if i == 19:
                raise
            time.sleep(.5)


def inspect_failures(docker, lower):
    assert lower.isdigit()
    # Both timestamps originate in the same database. Never match client and server clocks.
    where = (" from cw_run where created_at >= to_timestamp("+lower+"::numeric/1000000)"
             " and agent_key like 'smartload-%'")
    groups = sql(docker, "select status,count(*)"+where+" group by 1")
    status = {k:int(n) for k,n in (r.split("|") for r in groups.splitlines())}
    failed = sql(docker, "select id,coalesce(error->>'code','UNKNOWN')"+where+" and status='failed'")
    ids = dict(row.split("|") for row in failed.splitlines())
    reserved = int(sql(docker, "select count(*) from cw_usage where basis='RESERVED'"))
    examples, reasons, phases = [], Counter(), Counter()
    matched = set()
    for slot in SLOTS:
        if not ids:
            break
        log = docker("logs", "--tail", "6000", "cw54-"+slot, show=False)
        calls = [m for m in EVENT.findall(log) if m[0] in ids]
        for start in range(0,len(calls),200):
            part = calls[start:start+200]
            evidence = receipts(slot, [c[1] for c in part])
            for (run, _, mode, reason, code, first, elapsed), (seen, previous) in zip(part,evidence,strict=True):
                assert run not in matched
                matched.add(run)
                reasons[reason] += 1
                phase = "handled" if seen else "previousSocket" if previous else "notHandled"
                phases[phase] += 1
                if len(examples) < 12:
                    examples.append(dict(slot=slot, mode=mode, reason=reason, httpStatus=int(code),
                                         headersMs=int(first), elapsedMs=int(elapsed),
                                         handled=seen, previousSocket=previous))
    return dict(status=status, codes=dict(Counter(ids.values())), reserved=reserved,
                matched=len(matched), reasons=dict(reasons), phases=dict(phases), examples=examples)


def measure(docker, image, manifest, jar, dest, minutes):
    check_pair(docker,image)
    raw = dest.with_suffix(".raw.json")
    if dest.exists() or raw.exists() or not 1 <= minutes <= 120:
        raise ValueError("Choose new output and 1-120 minutes")
    assert digest(jar) == json.loads(manifest.read_text("utf8"))["jar"]
    before = [ready_receipts(slot) for slot in SLOTS]
    assert before[0]["arm"] == before[1]["arm"] and before[0]["holdMs"] == before[1]["holdMs"]
    print("BEGIN",dest.name,before[0]["arm"],before[0]["holdMs"],minutes,flush=True)
    c0 = counters(docker)
    since = sql(docker,"select floor(extract(epoch from clock_timestamp())*1000000)::bigint")
    # Old and new samples use exactly the same quota guard, closed loop, and success assertions.
    result = subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("evaluation_endurance.py")),
                             "endurance", manifest, raw, "--minutes", str(minutes), "--jar", jar])
    end = [receipts(slot) for slot in SLOTS]
    c1 = counters(docker)
    db = inspect_failures(docker,since)
    capture = json.loads(raw.read_text("utf8"))
    assert capture["restored"] and capture["jarSha256"] == digest(jar)
    assert len(capture["windows"]) == minutes
    assert result.returncode == (0 if capture["zeroErrors"] else 1)
    counts = {k:sum(b[k]-a[k] for a,b in zip(before,end)) for k in end[0] if k not in ("arm","holdMs")}
    n = capture["summary"]["success"]
    delta = {k:c1[k]-v for k,v in c0.items()}
    assert min(delta.values()) >= 0 and min(counts.values()) >= 0
    assert all((a["arm"],a["holdMs"])==(b["arm"],b["holdMs"]) for a,b in zip(before,end))
    valid = (db["status"] == {"completed":n} and db["reserved"]==0 and
             counts["unique"] == counts["handled"] == n and counts["duplicate"] == counts["untracked"] == 0)
    audit = dict(image=image, arm=end[0]["arm"], holdMs=end[0]["holdMs"], downstream=counts,
                 db=db, counters=delta, gate=valid and capture["zeroErrors"])
    record(dest,dict(**capture,audit=audit))
    print("END",dest.name, n,db["status"],counts,db["reasons"],"gate",audit["gate"],flush=True)
    return audit["gate"]


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("image", help="sha256:... of both disposable replicas")
    ap.add_argument("manifest",type=Path)
    ap.add_argument("jar",type=Path)
    ap.add_argument("dest",type=Path)
    ap.add_argument("--minutes",type=int,default=60)
    opt = ap.parse_args()
    if not measure(rehearsal.docker, opt.image, opt.manifest, opt.jar, opt.dest, opt.minutes):
        sys.exit("Collected evidence. Gate blocked.")
