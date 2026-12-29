"""Soak two isolated application containers. Only synthetic inputs, fixed model and explicit origins."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
import json
import math
import os
import random
import sys
import time
import urllib.request
import uuid

from smoke import BASE, ADMIN, request
from resilience_check import app, model
from production_check import candidate, configure

ORIGINS = ("http://127.0.0.1:18186", "http://127.0.0.1:18187")
if BASE == "http://127.0.0.1:18357":
    ORIGINS = ("http://127.0.0.1:18357", "http://127.0.0.1:18358")
GATE = "/v1/gateway/runs"


def send(replica, path, payload=None, idem=None):
    headers = {"Authorization": "Bearer "+ADMIN, "Content-Type": "application/json"}
    if idem:
        headers["Idempotency-Key"] = idem
    req = urllib.request.Request(ORIGINS[replica]+path,
        json.dumps(payload).encode() if payload is not None else None, headers)
    with urllib.request.build_opener().open(req, timeout=30) as res:
        if path.endswith("/events"):
            return [json.loads(line[6:])["type"] for line in res.read().decode().splitlines()
                    if line.startswith("data: ")]
        return json.load(res)


def attempt(replica, path, key, replay):
    idem = uuid.uuid4().hex
    body = dict(message="合成验收 测试专线 "+idem[:8])
    run = send(replica, path, body, idem)
    assert run["agentKey"] == key
    location = "/v1/runs/"+run["runId"]
    if replay:
        assert send(1-replica, path, body, idem)["runId"] == run["runId"]
    events = send(1-replica, location+"/events")
    assert events[-1] == "run.completed" and events.count("run.completed") == 1
    result = send(replica, location)
    assert result["status"] == "completed" and result["answer"] == "OK [1]"


def summary(rows):
    times = sorted(r[2] for r in rows if r[3] == "ok")
    result = dict(total=len(rows), success=len(times))
    for p in (50, 95, 99):
        result["p"+str(p)] = times[math.ceil(len(times)*p/100)-1] if times else None
    return result


def main():
    if not __debug__ or BASE != ORIGINS[0] or len(sys.argv)!=3 or os.getenv("CW_SOAK")!="isolated":
        raise SystemExit("Set CW_TEST_URL to the first isolated origin and CW_SOAK=isolated. Supply seconds and result file.")
    duration=int(sys.argv[1])
    assert 30<=duration<=7200
    clients = int(os.getenv("CW_ADMISSION_CLIENTS", "2"))
    interval = float(os.getenv("CW_ADMISSION_INTERVAL", "1.2"))
    if not (1 <= clients <= 12 and 0 <= interval <= 15):
        raise SystemExit("Use 1..12 clients and 0..15 seconds between requests")
    target=Path(sys.argv[2])
    ref=model("ok")
    key=app("admit",ref,None,timeoutSeconds=25)
    active=app("roll",ref,None,timeoutSeconds=25)
    candidate(active,ref)
    configure(active,"START",percent=50,minimum=10)
    original=request("/admin/launch")
    def policy(rev, config):
        return request("/admin/launch",dict(enabled=True,expectedRevision=rev,config=config),"PUT")
    version=policy(original["revision"],{**original["config"],"routes":[dict(channel="BOOTSTRAP",agent=key)]})
    cases=[("direct","/v1/agents/"+key+"/runs",key),("gateway",GATE,key),
           ("rollout","/v1/agents/"+active+"/runs",active)]
    rows=[]
    try:
        for _,path,agent in cases:
            for i in range(2):
                attempt(i,path,agent,True)
        stamp=datetime.now(timezone.utc).isoformat()
        start=time.perf_counter()
        def client(i):
            gen=random.Random(150+i)
            seq=0
            while time.perf_counter()-start < duration:
                name,path,agent=gen.choice(cases)
                t=time.perf_counter()
                replay=seq%10==0
                try:
                    attempt(i%2,path,agent,replay)
                    outcome="ok"
                except Exception as e:
                    outcome=type(e).__name__+"-"+str(getattr(e,"code",""))
                rows.append([round(t-start,2),name,round((time.perf_counter()-t)*1000),outcome,i%2,replay])
                seq+=1
                time.sleep(max(0,interval-(time.perf_counter()-t)))
        with ThreadPoolExecutor(clients) as pool:
            futures=[pool.submit(client,i) for i in range(clients)]
            while not all(f.done() for f in futures):
                time.sleep(10)
                print(round(time.perf_counter()-start),summary(rows),flush=True)
            for f in futures:
                f.result()
        rows.sort()
        report=dict(startUtc=stamp,seconds=duration,clients=clients,replicas=2,intervalSeconds=interval,
           warmupsPerCase=2,series=["offsetSeconds","case","ms","outcome","origin","replay"],
           total=summary(rows),cases={k:summary([r for r in rows if r[1]==k]) for k,_,_ in cases},
           outcomes=dict(Counter(r[3] for r in rows)),samples=rows)
        target.write_text(json.dumps(report,ensure_ascii=False,separators=(",",":"))+"\n","utf8")
        print(report["cases"],report["outcomes"])
        assert all(r[3]=="ok" for r in rows)
    finally:
        policy(version["revision"],original["config"])
        configure(active,"STOP",1)


if __name__=="__main__":
    main()
