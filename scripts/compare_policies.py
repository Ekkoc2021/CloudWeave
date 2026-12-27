"""Deterministic fault benchmark. Local lab only. Run without other workloads."""
from resilience_check import model, policy, app, begin
from smoke import request
from time import perf_counter, sleep
import math
import statistics
import json
import sys

N = 24


def measure(key, prompt):
    started = perf_counter()
    rid = begin(key, prompt)
    while True:
        record = request("/v1/runs/"+rid)
        if record["status"] in ("completed", "failed", "cancelled"):
            break
        sleep(.025)
    elapsed = (perf_counter()-started)*1000
    attempts = request("/admin/policies/attempts?runId="+rid)
    ok = record["status"]=="completed" and record.get("answer")=="OK [1]"
    if not ok:
        assert record["error"]["code"]=="MODEL_SERVER", record["error"]
    assert attempts
    return dict(ok=ok, ms=round(elapsed,2), calls=sum(a["attempt"]>0 for a in attempts),
                opened=sum(a["outcome"]=="CIRCUIT_OPEN" for a in attempts),
                upstream=sum(a["durationMs"] for a in attempts))


def summarize(samples):
    latency=sorted(x["ms"] for x in samples)
    return dict(n=len(samples), success=sum(x["ok"] for x in samples),
                p50=round(statistics.median(latency),1), p95=round(latency[math.ceil(.95*len(samples))-1],1),
                calls=sum(x["calls"] for x in samples), skipped=sum(x["opened"] for x in samples),
                upstreamMean=round(statistics.mean(x["upstream"] for x in samples),1))


def compare():
    primary,backup=model("transient"),model("ok")
    result={}
    for scenario in ("healthy","quarter","outage"):
        variants={
            "direct":dict(),
            "retry":dict(attempts=2),
            "backup":dict(fallbacks=[backup]),
            "breaker":dict(fallbacks=[backup],threshold=2,cooldownSeconds=300),
        }
        keys={name:app(scenario+name,primary,policy(scenario+name,**cfg))
              for name,cfg in variants.items()}
        samples={name:[] for name in variants}
        for key in keys.values():
            assert measure(key,"warmup")["ok"]
        for i in range(N):
            failure=scenario=="outage" or (scenario=="quarter" and i%4==3)
            names=list(keys)
            # Rotate order, with each primary request getting the same simulated response.
            offset=(i+i//4)%4
            for name in names[offset:]+names[:offset]:
                samples[name].append(measure(keys[name],("FAIL" if failure else "OK")+str(i)))
        for name,items in samples.items():
            row=summarize(items)
            expected=N if name in ("backup","breaker") else dict(healthy=N,quarter=3*N//4,outage=0)[scenario]
            assert row["success"]==expected,(scenario,name,row)
            result[scenario+"-"+name]=dict(summary=row,samples=items)
            print(scenario,name,row,flush=True)
    return result


if __name__=="__main__":
    report=compare()
    if len(sys.argv)>1:
        with open(sys.argv[1],"w",encoding="utf8") as out:
            json.dump(report,out,indent=2)
            out.write("\n")
