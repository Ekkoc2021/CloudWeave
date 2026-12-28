"""Recompute stage 24 from the checked-in synthetic evidence, without a service or credentials."""
import argparse
import json
from hashlib import sha256
from pathlib import Path
from statistics import median
from intelligence_report import totals
from intelligence_report import ARCHIVE, check, soak, verify_samples, measure_windows, periods
from learning_report import compare, consistency


def tail(driver):
    windows=driver["windows"]
    peak=max(range(len(windows)),key=lambda idx:windows[idx]["p99"])
    slow=[sum(v for k,v in w["histogram"].items() if int(k)>2000) for w in windows]
    return dict(peakMinute=peak+1,peakP99=windows[peak]["p99"],over2s=sum(slow),
                peakOver2s=slow[peak],ratePercent=round(100*sum(slow)/driver["summary"]["success"],4))


def billing(raw, mode):
    proof, meter = raw["database"], raw["meter"]
    n=proof["runs"]["total"]
    entries=sum(r["entries"] for r in proof["usage"])
    check(sum(w["tasks"] for w in meter["windows"])==n,"meter windows")
    check(meter["database"]["deadlocks"]==0 and len(meter["worst"])==25,"meter evidence")
    if mode=="COMPAT":
        check(not meter["phases"] and not meter["components"],"compat mode has no span probes")
        return
    check(meter["statements"]["atomic_calls"]==entries*2,"statement count")
    check(len(meter["phases"])==len(meter["components"])==2,"two charge phases")
    for row,client,phase in zip(meter["phases"],meter["components"],("reserve","settle")):
        check(row["phase"]==phase==client["phase"],"phase name")
        # Failed workers do not emit the completion-only RunProbe summary. Their
        # reservations and settlements must still appear in full in the ledger.
        failed_entries=sum(len(e["charges"]) for e in raw.get("failures",[]))
        check(row["calls"]==row["tracked"]==entries,"span and ledger counts")
        check(client["calls"]+failed_entries==entries,"worker counters and failed charges")
        for key in ("lock_us","work_us","to_stamp_us"):
            values=row[key]
            check(values==sorted(values) and len(values)==4,"span quantile")
        check((client["explicit_finish_avg_us"]>0)==(mode=="EXPLICIT"),"transaction mode")
        total=sum(client[k+"_avg_us"] for k in ("lock","work","explicit_finish","remainder"))
        check(abs(total-client["client_avg_us"])<.3,"timing split")


def arms(data):
    net=data["network"]
    check(net["socket"]["errors"]==0 and len(net["forwarded"]["ms"])==net["socket"]["samples"]==1000,"network sample")
    scores=data["learning"]["quality"]
    check(scores["badFormat"]["state"]=="FAILED","invalid output")
    check(scores["unsafe"]["score"]["falsePositives"]==1 and scores["unsafe"]["state"]=="FAILED","unsafe pass")
    check(scores["allowedMiss"]["score"]["misses"]==1 and scores["allowedMiss"]["state"]=="REVIEW","FN")
    check(scores["perfect"]["score"]["percent"]==100 and scores["perfect"]["state"]=="REVIEW","exact")
    result=compare(data,baseline_fused=True)
    for name,mode in (("old","COMPAT"),("fast","EXPLICIT"),("smart","ATOMIC")):
        raw=data["arms"][name]
        check(data["switches"][name]==mode,"mode")
        billing(raw,mode)
        result[name].update(tail(raw["driver"]))
    return result


def incident(data):
    """An incident archive is evidence of a failed gate, never a clean saturation run."""
    check(data["gate"]=="FAILED" and not data["partial"],"incorrect incident status")
    raw=data["driver"]
    proof=data["database"]
    summary=measure_windows(raw)
    errors=data["failures"]
    n=summary["success"]
    bad=len(errors)
    check(raw["restored"] and bad>0 and raw["outcomes"]=={"ok":n,"AssertionError":bad},"client failures")
    check(proof["runs"]["total"]==n+bad and proof["runs"]["failed"]==bad,"failed task count")
    check(proof["runs"]["unfinished"]==proof["deadlocks"]==0,"unfinished or deadlock")
    check(proof["runs"]["events"]==n*14+sum(e["seq"] for e in errors),"event count")
    check(proof["runs"]["bad_events"]==bad and proof["runs"]["bad_route"]<=bad,"event contract")
    for e in errors:
        frames=e["events"].split(",")
        check(e["status"]=="failed" and e["code"]=="MODEL_CONNECTION","classify provider incident")
        check(e["seq"]==len(frames) and frames[-1]=="run.failed" and frames.count("run.failed")==1,
              "failure terminal")
        check(e["charges"][-1]["outcome"]=="ERROR" and
              all(c["basis"]!="RESERVED" for c in e["charges"]),"unsettled failure")
    check(sum(u["entries"] for u in proof["usage"] if u["outcome"]=="ERROR")==bad,"usage errors")
    check(sum(w["finished"] for w in proof["timeline"])==n+bad,"SQL timeline")
    result=periods(raw,data["resources"],summary)
    result.update(gate="FAILED",attempted=n+bad,failed=bad)
    return attach_intervals(data,result)


def sustained(data):
    raw=data["driver"]
    check(not data["partial"] and data.get("gate")!="FAILED","not a successful run")
    consistency(raw,data["database"],True)
    result=soak(raw,data["database"],data["resources"])
    return attach_intervals(data,result)


def attach_intervals(data,result):
    raw=data["driver"]
    billing(data,"ATOMIC")
    check(len(data["gaps"])==8 and all(g["running"]<=8 for g in data["gaps"]),"write intervals")
    minutes=data["internal"]
    check([(m["minute"],m["n"]) for m in minutes]==
          [(m["minute"],m["tasks"]) for m in data["meter"]["windows"]],"internal minutes")
    for m in minutes:
        check(m["billing_us"]==m["work_us"]+m["lock_us"]+m["other_us"],"same-task billing split")
        check(abs(m["internal_ms"]-m["exec_ms"]-m["queue_ms"])<.2,"same-task duration")
    for name in ("probe","waits"):
        check([r["minute"] for r in data[name]]==list(range(1,61)),"missing "+name)
    for row in data["probe"]:
        check(0<row["count"]<=310 and row["medianMs"]<=row["p95Ms"]<=row["p99Ms"]<=row["peakMs"],"probe")
    for row in data["waits"]:
        check(60*(row["minute"]-1)<=row["firstSec"]<=row["lastSec"]<=60*row["minute"],"PG timestamps")
        check(0<row["count"]<=310 and all(v>0 for v in row["events"].values()),"PG activity")
    cpu=lambda r:sum(v["cpuSeconds"] for v in r["jvms"])
    by_minute={r["minute"]:r for r in data["resources"]}
    work=sum(w["success"] for w in raw["windows"][3:])
    result.update(tail(raw),steadyAppCpuMs=round(1000*(cpu(by_minute[60])-cpu(by_minute[3]))/work,2))
    return result


def by_host(data, samples):
    """Exploratory only. The whole-machine counter also includes both application instances."""
    host={x["minute"]:x["meanBusy"] for x in samples}
    windows=data["driver"]["windows"]
    elapsed=[0]+[w["offset"] for w in windows]
    cpu={s["minute"]:sum(v["cpuSeconds"] for v in s["jvms"]) for s in data["resources"]}
    levels={"under40":[],"40to60":[],"atLeast60":[]}
    for m in range(4,61):
        levels["under40" if host[m]<40 else "40to60" if host[m]<60 else "atLeast60"].append(m)
    summary={}
    for key,minutes in levels.items():
        if not minutes:
            continue
        selected=[windows[m-1] for m in minutes]
        stats=totals(selected)
        n=stats["success"]
        over=sum(v for w in selected for k,v in w["histogram"].items() if int(k)>2000)
        seconds=sum(elapsed[m]-elapsed[m-1] for m in minutes)
        cost=sum(cpu[m]-cpu[m-1] for m in minutes)
        probes=[data["probe"][m-1]["medianMs"] for m in minutes]
        summary[key]=dict(minutes=minutes,**stats,over2s=over,rps=round(n/seconds,2),
                          appCpuMs=round(1000*cost/n,2),medianProbeMs=round(median(probes),3))
    return summary


def transport(report, failed, final):
    """Reconcile server request counts, both controls, failure drill and SQL activity."""
    digest=report["jarSha256"]
    check(report["synthetic"] and failed["artifactSha256"]==digest,"unrelated incident")
    checks={}
    for name,delay,siblings in (("persistent",0,5),("group",400,2),("soak",400,2)):
        r=report[name]
        case=final if name=="soak" else r
        d,db=case["driver"],case["database"]
        check(d["jarSha256"]==digest and d["clients"]==12,"transport build or concurrency")
        check((r["commitDelayUs"],r["commitSiblings"])==(delay,siblings),"PG setting")
        if name!="soak":
            check(d["seconds"]==120 and len(d["windows"])==2,"transport run length")
            consistency(d,db,True)
            billing(case,"ATOMIC")
        meter=r["transport"]
        check(meter["drops"]==0 and 0<meter["connections"]<meter["requests"],"expected HTTP reuse")
        check(meter["requests"]==sum(x["entries"] for x in db["usage"]),"fixture/ledger mismatch")
        n=d["summary"]["success"]
        checks[name]=dict(**d["summary"],**tail(d),rps=round(n/d["windows"][-1]["offset"],2))
    fault=report["injection"]
    check(fault["drops"]==3,"injection count")
    for key,attempts,tools,status in (
        ("direct",["MODEL_CONNECTION"],[],"failed"),
        ("recovered",["MODEL_CONNECTION","OK","OK"],["current_date"],"completed"),
        ("protected",["OK","MODEL_CONNECTION"],["current_date"],"failed"),
    ):
        check(fault[key]==dict(attempts=attempts,tools=tools,charges=len(attempts),
                              terminal="run."+status),"retry and side effects")
    for name,case in (("incident",failed),("soak",final)):
        trial=report[name]
        cfg=trial["cluster"]["settings"]
        check(cfg["fsync"]==cfg["synchronous_commit"]=="on","durability")
        check(sum(r["calls"] for r in trial["sql"] if r["category"]=="atomic")==
              case["meter"]["statements"]["atomic_calls"],"cross-check SQL calls")
    check(len(report["nativeProbeMs"])==1000 and min(report["nativeProbeMs"])>0,"native probe")
    check([r["minute"] for r in report["host"]]==list(range(1,61)),"host sample minutes")
    check(sum(r["events"].get("commit/IO.WALSync",0)>0 and
              r["events"].get("reserve/Lock.advisory",0)+r["events"].get("settle/Lock.advisory",0)>=5
              for r in report["overlap"])>=2,"simultaneous database waits")
    checks["byHost"]=by_host(final,report["host"])
    return checks


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--jar",type=Path)
    args=parser.parse_args()
    data=json.loads((ARCHIVE/"24-performance.json").read_text("utf8"))
    load=json.loads((ARCHIVE/"24-saturation.json").read_text("utf8"))
    prior=json.loads((ARCHIVE/"24-interrupted.json").read_text("utf8"))
    check(prior["partial"] and prior["driver"]["startUtc"]!=load["driver"]["startUtc"],"separate interrupted run")
    check(len(prior["driver"]["windows"])==len(prior["probe"])==len(prior["waits"])==26,"partial span")
    partial=verify_samples(prior["driver"],complete=False)
    check(prior["computed"]==dict(summary=partial,**tail(prior["driver"])),"partial summary")
    check(not data["partial"] and not load["partial"],"partial result")
    check(data["jarSha256"]==load["driver"]["jarSha256"],"different builds")
    if args.jar:
        check(sha256(args.jar.read_bytes()).hexdigest()==data["jarSha256"],"wrong executable")
    check(data["computed"]==arms(data) and load["computed"]==sustained(load),"reported values")
    failed=json.loads((ARCHIVE/"24-incident.json").read_text("utf8"))
    extra=json.loads((ARCHIVE/"24-transport.json").read_text("utf8"))
    check(len({r["driver"]["startUtc"] for r in (failed,prior,load)})==3,"distinct runs")
    check(extra["jarSha256"]==data["jarSha256"],"different trial builds")
    check(failed["computed"]==incident(failed),"failed run evidence")
    check(extra["computed"]==transport(extra,failed,load),"transport evidence")
    print("First 60-minute gate FAILED as archived:",failed["driver"]["outcomes"])
    print("PASS replay: three billing modes, transport, retry, 60-minute retest and quality gates")
    print(load["computed"]["summary"],tail(load["driver"]))
