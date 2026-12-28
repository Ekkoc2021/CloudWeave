"""Offline cross-check of the stage 23 archive. Standard library only."""
import argparse
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path

from intelligence_report import ARCHIVE, check, quantiles, soak, totals


def consistency(driver, db, fused):
    n=driver["summary"]["success"]
    check(driver["restored"] and driver["synthetic"],"missing quota restoration")
    check(driver["summary"]==totals(driver["windows"]) and driver["outcomes"]=={"ok":n},"driver")
    check(db["runs"]==dict(total=n,events=n*14,failed=0,unfinished=0,bad_events=0,bad_route=0),"event ledger")
    check(db["deadlocks"]==0 and sum(row["finished"] for row in db["timeline"])==n,"database")
    c=db["components"]
    check(c["tasks"]==n and c["missing"]==0 and c["server_samples"]==(n if fused else 0),"worker samples")
    check(len(db["worst"])==25 and all(r["billing_ops"]>=10 for r in db["worst"]),"worst tasks")
    check(len(db["usage"])==3 and all(row["outcome"]=="OK" and row["runs"]==n for row in db["usage"]),"charges")
    check(next(row["entries"] for row in db["usage"] if row["origin"]=="CHAT")==n*3,"decisions")


def compare(data, baseline_fused=False):
    result={}
    for mode in ("old","fast","smart"):
        raw=data["arms"][mode]
        driver,db=raw["driver"],raw["database"]
        check(driver["jarSha256"]==data["jarSha256"],"different executable")
        consistency(driver,db,baseline_fused or mode!="old")
        check(driver["seconds"]==120 and driver["clients"]==12 and len(driver["windows"])==2,"arm length")
        for w in driver["windows"]:
            check(w["outcomes"]=={"ok":w["success"]} and all(w[k]==v for k,v in totals([w]).items()),"minute")
        last=driver["windows"][-1]
        result[mode]=dict(**driver["summary"],rps=round(driver["summary"]["success"]/last["offset"],2),
                          secondMinute=totals([last]),secondRps=last["rps"],components=db["components"])
    raw=data["learning"]
    check(raw["synthetic"] and raw["originalTokens"]>raw["retainedTokens"],"compaction")
    result["skills"]={}
    for name in ("serial","batched","compact"):
        rows=[r for r in raw["samples"] if r["variant"]==name]
        check(len(rows)>=8 and all(r["success"] for r in rows),"workflow")
        result["skills"][name]=dict(**quantiles(Counter(r["ms"] for r in rows)),
                                    inputMedian=quantiles(Counter(r["promptEstimate"] for r in rows))["p50"])
    check(result["skills"]["compact"]["inputMedian"]<result["skills"]["serial"]["inputMedian"],"no prompt savings")
    result["cold"]={}
    for name,k in (("single",5),("batch",2),("warm",1)):
        rows=[r for r in raw["cold"] if r["mode"]==name]
        check(len(rows)==6 and all(r["onlineCalls"]==k for r in rows),"candidate calls")
        result["cold"][name]=dict(**quantiles(Counter(r["ms"] for r in rows)),onlineCalls=k,
                                   withWarmup=quantiles(Counter(round(r["ms"]+r["warmMs"],2) for r in rows)))
    return result


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--jar",type=Path)
    args=parser.parse_args()
    data=json.loads((ARCHIVE/"23-performance.json").read_text("utf8"))
    load=json.loads((ARCHIVE/"23-saturation.json").read_text("utf8"))
    check(not data["partial"] and not load["partial"],"partial")
    initial=json.loads((ARCHIVE/"23-initial.json").read_text("utf8"))
    delivery=json.loads((ARCHIVE/"23-delivery.json").read_text("utf8"))
    check(data["jarSha256"]==initial["driver"]["jarSha256"]==delivery["initial"],"initial build mismatch")
    check(delivery["release"]==load["driver"]["jarSha256"],"release mismatch")
    check(set(delivery["changed"])=={"BOOT-INF/classes/static/"+f for f in ("index.html","business.js")},"unexpected artifact changes")
    compare(dict(data,learning=delivery["finalLearning"]))
    for result in (initial,load):
        gaps=result["gaps"]
        check(len(gaps)==8 and gaps[0]["silence_ms"]==max(g["silence_ms"] for g in gaps),"write gaps")
        check(all(0<=g["running"]<=8 and 0<=g["queued"]<=12 for g in gaps),"occupancy")
    check([m["minute"] for m in load["probe"]]==list(range(1,61)),"probe windows")
    check(all(0<m["count"]<=61 and len(m["jvmMaxMs"])==2 and m["medianMs"]<=m["peakMs"] for m in load["probe"]),"probe values")
    consistency(initial["driver"],initial["database"],True)
    check(initial["computed"]==soak(initial["driver"],initial["database"],initial["resources"]),"first soak summary")
    if args.jar:
        check(sha256(args.jar.read_bytes()).hexdigest()==delivery["release"],"wrong jar")
    consistency(load["driver"],load["database"],True)
    check(data["computed"]==compare(data),"comparison")
    check(load["computed"]==soak(load["driver"],load["database"],load["resources"]),"soak summary")
    print("PASS 3 arms, two full hours, DB, metering, task metrics, cold batches, learning and compression")
    print(load["computed"]["summary"])
