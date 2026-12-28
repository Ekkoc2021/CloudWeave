"""Offline recalculation from the synthetic lab archives. Standard library only."""
from collections import Counter
import json
import math
from pathlib import Path

ARCHIVE=Path(__file__).resolve().parents[1]/"docs/verification"


def check(value, field):
    if not value:
        raise ValueError(field)


def quantiles(rows, key):
    values=sorted(r[key] for r in rows if key in r and r["outcome"]=="ok")
    return {"p"+str(p):values[math.ceil(p*len(values)/100)-1] for p in (50,95,99)} if values else {}


def replay(rows, summary, seconds):
    counts=Counter(r["outcome"] for r in rows)
    check(sum(counts.values())==summary["count"] and counts==summary["outcomes"],"offered load")
    check(summary["completedPerSecond"]==round(counts["ok"]/seconds,2),"throughput")
    for k in ("ms","lag","firstAnswer","submit","stream","read"):
        check(quantiles(rows,k)==summary["times"][k],"timing "+k)
    for r in rows:
        if r["outcome"]=="ok" and r["mode"]!="search":
            check(0<r["submit"]<=r["firstAnswer"]<=r["ms"],"event order")
            check(abs(r["ms"]-sum(r[k] for k in ("submit","stream","read")))<20,"missing leg")


def report(stage):
    d=json.loads((ARCHIVE/f"{stage}-capacity.json").read_text("utf8"))
    check(d["synthetic"] and d["quotaRestored"] and d["stage"]==stage,"environment")
    runs=d["runs"]
    check(len(runs)=={25:17,26:8,30:4}[stage],"arms")
    for r in runs:
        replay(r["rows"],r["summary"],r["seconds"])
        check(set(r["byRoute"])=={row["mode"] for row in r["rows"]},"tenant scope")
        for route,s in r["byRoute"].items():
            replay([row for row in r["rows"] if row["mode"]==route],s,r["seconds"])
    if stage==25:
        check(d["recovered"] and runs[-1]["summary"]["outcomes"]=={"ok":1,"429/QPS_LIMIT":7},"limit")
        check([r["clients"] for r in runs[:12]]==[1,4,8,12]*3,"ramp")
        check([r["offeredPerSec"] for r in runs[12:16]]==[6,15,30,30],"rates")
    print("PASS",stage,len(runs),"arms",sum(len(r["rows"]) for r in runs),"offers")
    return runs


if __name__=="__main__":
    for stage in (25,26,30):
        if stage==25 or (ARCHIVE/f"{stage}-capacity.json").exists():
            report(stage)
