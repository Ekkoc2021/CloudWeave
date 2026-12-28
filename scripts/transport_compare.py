"""Verify a paired run, retaining all samples and whole-interval Docker counters."""
from launch_report import ARCHIVE, check, report, quantiles
import json


def comparison(runs, counters):
    check([r["reuse"] for r in runs]==[True,False,False,True,False,True,True,False],
          "expected ABBA BAAB")
    check(all(r["clients"]==8 and r["summary"]["outcomes"]=={"ok":64}
              and r["mode"]=="smart" for r in runs),"not the same workload")
    groups={}
    for flag, name in ((True,"persistent"),(False,"short")):
        selected=[r for r in runs if r["reuse"]==flag]
        rows=[x for r in selected for x in r["rows"]]
        groups[name]=dict(n=len(rows),rps=round(len(rows)/sum(r["seconds"] for r in selected),2),
                          quantiles={k:quantiles(rows,k) for k in ("submit","stream","firstAnswer","read","ms")})
    start,stop=counters
    n=sum(len(r["rows"]) for r in runs)
    def reads(record):
        return {r["category"]:r["calls"] for r in record["sql"]}
    before,after=reads(start),reads(stop)
    sql={k:v-before.get(k,0) for k,v in after.items()}
    check(min(sql.values())>=0 and sql["atomic"]>=10*n,"SQL counters")
    cpu={k:round((value-start["cpu"][k])/1000/n,3) for k,value in stop["cpu"].items()}
    check(min(cpu.values())>0,"CPU counters")
    return dict(groups=groups,intervalSqlCalls=sql,cpuMsPerTask=cpu,
                registryPerTask=round(sql["registry"]/n,2))


if __name__=="__main__":
    counters=json.loads((ARCHIVE/"26-counters.json").read_text("utf8"))
    result=comparison(report(26),counters)
    check(json.loads((ARCHIVE/"26-drill.json").read_text("utf8"))==result,"derived report")
    print(json.dumps(result,indent=2))

    import csv
    with (ARCHIVE/"26-batch.csv").open(encoding="utf8") as f:
        samples=list(csv.DictReader(f))
    check([(int(r["round"]),int(r["width"]),r["mode"]) for r in samples]==[
        (i,8,"batch" if (i+j)%2==0 else "single") for i in range(-6,40) for j in (0,1)],
        "batch pair order")
    for mode in ("single","batch"):
        points=[dict(outcome="ok",us=int(r["us"])) for r in samples
                if int(r["round"])>=0 and r["mode"]==mode]
        print(mode,quantiles(points,"us"))
