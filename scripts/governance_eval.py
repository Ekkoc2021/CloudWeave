"""Two local JVMs and a shared disposable DB only. --live consumes real CHAT quota.
Start both servers with the same synthetic allowlist. Keep the project idle during measurement.
"""
from governance_check import BASE, PORTS, PRICES, config, submit, wait_result, statement
from resilience_check import model, policy, app
from smoke import request, TAG
from concurrent.futures import ThreadPoolExecutor
from time import perf_counter
from math import ceil
import argparse
import json
from pathlib import Path


def stats(numbers):
    values=sorted(numbers)
    return [values[ceil(len(values)*p)-1] for p in (.5,.95,.99)]


def sample(agent, n, prompt):
    start=perf_counter()
    status, body=submit(PORTS[n%2],agent,prompt)
    if status!=202:
        raise RuntimeError((status,body.get("code")))
    result,t=wait_result(body["runId"])
    ms=round((perf_counter()-start)*1000,2)
    calls=[{k:r[k] for k in ("decision","basis","outcome","input_tokens","output_tokens","elapsed_ms","lock_us","origin")}
           for r in t["usage"]]
    assert result["status"]=="completed" or t["failure"]=="MODEL_SERVER",t["failure"]
    return dict(n=n,replica=n%2+1,injected="FAIL" in prompt,ok=result["status"]=="completed",
                answerOk="OK" in (result.get("answer") or "").upper(),
                ms=ms,total=t["total_ms"],queue=t["queue_ms"],lockUs=t["lock_us"],
                outcomes=[a["outcome"] for a in t["attempts"]],calls=calls)


def summarize(rows):
    attempted=[c for r in rows for c in r["calls"] if c["basis"]!="NONE"]
    return dict(n=len(rows),ok=sum(r["ok"] for r in rows),calls=len(attempted),
                estimated=sum(c["basis"]=="ESTIMATED" for c in attempted),
                opened=sum("CIRCUIT_OPEN" in r["outcomes"] for r in rows),
                downgraded=sum(c["decision"]=="DOWNGRADE" for c in attempted),
                tokens=sum(c["input_tokens"]+c["output_tokens"] for c in attempted),
                **{k:stats([r[k] for r in rows]) for k in ["ms","total","queue","lockUs"]})


def version(name,provider,remote):
    key=name+TAG
    request("/admin/models/"+key,dict(expectedRevision=0,enabled=True,config=dict(
        name=name,provider=provider,model=remote,kind="CHAT",maxTokens=512,
        tools=False,streaming=False,temperature=0)),"PUT")
    return key+"@1"


def experiment(live):
    base=request(BASE)["config"]
    output={}
    try:
        if live:
            first=version("real-a","chat","deepseek-v4-flash")
            second=version("real-b","alt","qwen3.6-flash")
            rates={"chat/deepseek-v4-flash":dict(input=1000,output=3000),
                   "alt/qwen3.6-flash":dict(input=500,output=1500)}
            main="chat/deepseek-v4-flash"
            strategies={"routeA":(first,None),"routeB":(second,None),
                        "budget":(first,policy("real-cheap",[second]))}
        else:
            first,second=model("transient"),model("ok")
            rates=PRICES
            main="lab/transient"
            strategies={"direct":(first,None),"retry":(first,policy("retry",attempts=2)),
                        "backup":(first,policy("backup",[second])),
                        "circuit":(first,policy("circuit",[second],threshold=2,cooldownSeconds=15)),
                        "budget":(first,policy("cheap",[second]))}
        for name,(primary,p) in strategies.items():
            budget=name=="budget"
            tariff={**rates,main:dict(input=9999999,output=9999999)} if budget else rates
            cap=statement()['counterNano']//10000000+100 if budget else 0
            config(base,prices=tariff,dailyCents=cap,allowDowngrade=budget)
            agent=app("bench-"+name.lower(),primary,p,timeoutSeconds=60)
            if not live:
                for k in range(2):
                    sample(agent,k,"warmup")
            before=statement()["ledgerNano"]
            started=perf_counter()
            if live:
                rows=[sample(agent,n,"Reply with exactly OK. Test "+str(n)) for n in range(3)]
            else:
                rows=[]
                with ThreadPoolExecutor(4) as clients:
                    for i in range(0,32,4):
                        def execute(n):
                            return sample(agent,n,("FAIL " if 8<=n<24 else "PASS ")+str(n))
                        rows.extend(clients.map(execute,range(i,i+4)))
            duration=round(perf_counter()-started,3)
            after=statement()
            assert after["differenceNano"]==0
            report=summarize(rows)
            report.update(seconds=duration,nano=after["ledgerNano"]-before)
            expected=0
            for row in rows:
                for c in row["calls"]:
                    if c["basis"]=="NONE":
                        continue
                    rate=tariff[main] if not budget and (not live or name=="routeA") else rates[
                        "alt/qwen3.6-flash" if live else "lab/ok"]
                    expected+=rate["input"]*c["input_tokens"]+rate["output"]*c["output_tokens"]
            assert expected==report["nano"],(expected,report["nano"])
            if not live:
                assert report["ok"]==(16 if name in ("direct","retry") else 32)
                assert report["ok"]==sum(r["answerOk"] for r in rows)
            if budget:
                assert report["downgraded"]==len(rows)
            print(name,report,flush=True)
            output[name]={"summary":report,"rows":rows,"rates":tariff}
        return output
    finally:
        config(base)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--live",action="store_true")
    parser.add_argument("--output",required=True)
    args=parser.parse_args()
    results=experiment(args.live)
    Path(args.output).write_text(json.dumps(results,indent=2,ensure_ascii=False)+"\n",encoding="utf8")
