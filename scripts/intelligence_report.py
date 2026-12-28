"""Offline phase 22 verification and reporting. Python standard library only."""
import argparse
import hashlib
import json
import math
from collections import Counter
from pathlib import Path

ARCHIVE = Path(__file__).resolve().parents[1]/"docs/verification"


def check(condition, label):
    if not condition:
        raise ValueError(label)


def quantiles(histogram):
    n = sum(histogram.values())
    check(n > 0, "empty histogram")
    result = {}
    seen = 0
    for value, amount in sorted(histogram.items()):
        check(math.isfinite(value) and value>0 and isinstance(amount, int) and amount>0, "invalid observation")
        seen += amount
        for p in (50,95,99):
            if seen>=math.ceil(n*p/100):
                result.setdefault("p"+str(p),value)
    return dict(success=n,**result)


def totals(windows):
    histogram = Counter()
    for w in windows:
        histogram.update({int(ms):n for ms,n in w["histogram"].items()})
    return quantiles(histogram)


def performance(data):
    raw=data["routing"]
    check(raw["synthetic"] and raw["rounds"]==5 and raw["warmup"]==1,"query settings")
    results=[]
    keys={"抢修":"fix","复通":"fix","天气":"","降雨":"","计费":"pay","月租":"pay"}
    check(len(raw["rows"])==135, "comparison size")
    for side in ("skill","tool"):
        prompts=list(keys) if side=="skill" else ["抢修","复通","天气"]
        for mode in ("KEYWORD","VECTOR","HYBRID"):
            group = [r for r in raw["rows"] if r["mode"]==mode and r["side"]==side]
            check(Counter(r["word"] for r in group)==Counter({word:5 for word in prompts}),"rotations")
            for r in group:
                check(r["goal"]==keys[r["word"]] and r["hit"] in ("fix","pay",""),"invalid label")
            correct=sum(r["hit"]==r["goal"] for r in group)
            missed=sum(bool(r["goal"]) and not r["hit"] for r in group)
            wrong=sum(bool(r["hit"]) and r["hit"]!=r["goal"] for r in group)
            check(correct+missed+wrong==len(group),"confusion totals")
            results.append(dict(side=side,mode=mode,correct=correct,missed=missed,wrong=wrong,
                                **quantiles(Counter(r["ms"] for r in group))))
    raw=data["pools"]
    check(raw["synthetic"] and raw["warmupRound"]==-1 and len(raw["samples"])==63,"pool settings")
    pools=[]
    for count in (2,8,32):
        rows=[r for r in raw["samples"] if r["size"]==count]
        check([r["round"] for r in rows]==list(range(-1,20)), "missing pool round")
        check(all(r["calls"]==["search_tools","biz_joint"] for r in rows),"tool path changed")
        pools.append(dict(size=count,warmup=rows[0]["ms"],**quantiles(Counter(r["ms"] for r in rows[1:]))))
    return dict(routes=results,pools=pools)


def verify_samples(raw, complete=True):
    summary=measure_windows(raw,complete)
    check(raw["outcomes"]=={"ok":summary["success"]},"failed requests")
    return summary


def measure_windows(raw,complete=True):
    """Verify the histogram and count every outcome, including unsuccessful requests."""
    outcomes=Counter()
    windows=raw["windows"]
    check(raw["clients"]==12 and raw["seconds"]==3600 and raw["concurrent"]==12,"load settings")
    check(len(windows)==60 if complete else 0<len(windows)<=60,"minute count")
    previous=0
    for i,window in enumerate(windows,1):
        check(abs(window["offset"]-60*i)<15 and window["offset"]>previous,"wrong window offset")
        stats=totals([window])
        check(all(window[k]==v for k,v in stats.items()),"minute histogram disagrees")
        check(window["outcomes"].get("ok")==stats["success"],"wrong successful count")
        check(all(isinstance(n,int) and n>0 for n in window["outcomes"].values()),"invalid counts")
        outcomes.update(window["outcomes"])
        check(window["rps"]==round(stats["success"]/(window["offset"]-previous),2),"rate")
        check(len(window["runtime"])==2 and all(r["dbTimeouts"]==0 for r in window["runtime"]),"pool timeout")
        previous=window["offset"]
    summary=totals(windows)
    check(raw["summary"]==summary and raw["outcomes"]==dict(outcomes),"aggregate mismatch")
    return dict(**summary,rps=round(summary["success"]/previous,2),seconds=previous)


def soak(raw,proof,samples):
    check(raw["synthetic"] and raw["restored"],"quota or fixture")
    summary=verify_samples(raw)
    check(proof["runs"]["total"]==summary["success"] and proof["deadlocks"]==0,"database counts")
    check(all(proof["runs"][f]==0 for f in ("failed","unfinished","bad_events","bad_route")),"database proof")
    check(sum(row["finished"] for row in proof["timeline"])==summary["success"],"SQL timeline")
    check(0<proof["timings"]["avg_running"]<=8,"capacity")
    check(len(proof["usage"])==3,"unexpected usage types")
    usage={r["origin"]:r for r in proof["usage"]}
    for name in ("CHAT","SKILL_ROUTE","TOOL_SEARCH"):
        u=usage[name]
        check(u["outcome"]=="OK" and u["runs"]==summary["success"],"run metering")
        check(u["entries"]>=u["runs"],"missing charges")
    check(usage["CHAT"]["entries"]==3*summary["success"],"expected three decisions")
    check(sum(w["entries"] for w in proof["waits"] if w["label"]=="admission")==summary["success"],"admission")
    return periods(raw,samples,summary)


def periods(raw,samples,summary):
    by_minute={int(s["minute"]):s for s in samples}
    start=min(by_minute)
    check(len(samples)==len(by_minute)==61-start and set(by_minute)==set(range(start,61)),"JVM minute gap")
    for i,s in by_minute.items():
        check(len(s["jvms"])==2 and abs(s["elapsed"]-i*60)<2,"JVM sample drift")
    windows=raw["windows"]
    periods=[]
    for first in range(0,60,10):
        last=first+10
        block=totals(windows[first:last])
        duration=windows[last-1]["offset"]-(windows[first-1]["offset"] if first else 0)
        a=max(start,first)
        cpu=lambda minute:sum(vm["cpuSeconds"] for vm in by_minute[minute]["jvms"])
        timed_count=sum(w["success"] for w in windows[a:last])
        check(timed_count and cpu(last)>cpu(a),"invalid CPU window")
        resident=sum(vm["residentMiB"] for vm in by_minute[last]["jvms"])
        periods.append(dict(begin=first+1,end=last,**block,rps=round(block["success"]/duration,2),
                            cpuFrom=a+1,appCpuMs=round(1000*(cpu(last)-cpu(a))/timed_count,2),
                            rssMiB=round(resident,1)))
    return dict(summary=summary,periods=periods)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--jar",type=Path)
    parser.add_argument("--partial",type=Path,help="validate closed windows in an active driver file")
    args=parser.parse_args()
    if args.partial:
        print(verify_samples(json.loads(args.partial.read_text("utf8")),complete=False))
    else:
        comparison=json.loads((ARCHIVE/"22-performance.json").read_text("utf8"))
        load=json.loads((ARCHIVE/"22-saturation.json").read_text("utf8"))
        check(not comparison["partial"] and not load["partial"],"unfinished run")
        check(load["driver"]["jarSha256"]==comparison["jarSha256"],"different artifacts")
        links=comparison["handoffs"]
        check(links["total"]==links["distinct_parents"]==links["distinct_children"]==links["completed"]>0 and
              links["orphan"]==links["drift"]==0 and links["workflow_parents"]>0,"receipt integrity")
        if args.jar:
            check(hashlib.sha256(args.jar.read_bytes()).hexdigest()==comparison["jarSha256"],"build mismatch")
        perf=performance(comparison)
        busy=performance(comparison["concurrent"])
        check(busy==comparison["concurrent"]["computed"],"concurrent load data disagree")
        sustained=soak(load["driver"],load["database"],load["resources"])
        check(perf==comparison["computed"] and sustained==load["computed"],"published numbers differ")
        print(json.dumps(dict(perf=perf,concurrent=busy,load=sustained),indent=2))
