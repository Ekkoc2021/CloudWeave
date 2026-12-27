"""Two isolated replicas. Verify both SSE terminal events and immutable HTTP results."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
import json
import os
import random
import sys
import time
import uuid

from admission_soak import GATE, summary
from pressure_check import ORIGINS, local, send
from production_check import candidate, configure
from resilience_check import app, model
from smoke import BASE, request


def attempt(origin, path, agent, replay):
    key = uuid.uuid4().hex
    body = dict(message="线路验收 "+key[:8])
    run = send(origin, path, body, key)
    assert run["agentKey"] == agent
    if replay:
        assert send(1-origin, path, body, key)["runId"] == run["runId"]
    uri = "/v1/runs/"+run["runId"]
    events = send(1-origin,uri+"/events")
    assert events[-1] == "run.completed" and events.count("run.completed")==1
    result = send(origin,uri)
    assert result["status"] == "completed" and result["answer"] == "OK [1]"


def main(duration, dest):
    if BASE!=ORIGINS[0] or os.getenv("CW_SOAK")!="isolated" or not 30<=duration<=3600:
        raise SystemExit("Use a disposable lab with CW_SOAK=isolated")
    local.reuse=True
    def snapshots():
        return [send(i,"/admin/instance/runtime") for i in (0,1)]
    # Check authorization and both endpoints before making temporary routing changes.
    from smoke import VIEWER, OTHER
    for denied in (VIEWER, OTHER):
        request("/admin/instance/runtime", token=denied, status=403)
    snapshots()
    ref=model("ok")
    direct=app("steady",ref,None,timeoutSeconds=25)
    canary=app("canary",ref,None,timeoutSeconds=25)
    candidate(canary,ref)
    configure(canary,"START",percent=50,minimum=10)
    cases=[("agent","/v1/agents/"+direct+"/runs",direct),("gateway",GATE,direct),
           ("trial","/v1/agents/"+canary+"/runs",canary)]
    original=request("/admin/launch")
    def policy(rev,config):
        return request("/admin/launch",dict(enabled=True,expectedRevision=rev,config=config),"PUT")
    changed=policy(original["revision"],dict(original["config"],routes=[dict(channel="BOOTSTRAP",agent=direct)]))
    rows=[]
    snapshots_by_time={}
    clients=6
    period=.75
    try:
        for _,path,agent in cases:
            attempt(0,path,agent,True)
            attempt(1,path,agent,True)
        snapshots_by_time["0"]=snapshots()
        stamp=datetime.now(timezone.utc).isoformat()
        start=time.perf_counter()
        def user(i):
            local.reuse=True
            randomizer=random.Random(170+i)
            seq=0
            while time.perf_counter()-start<duration:
                t=time.perf_counter()
                name,path,agent=randomizer.choice(cases)
                replay=seq%10==0
                try:
                    attempt(i%2,path,agent,replay)
                    status="ok"
                except Exception as exc:
                    status=type(exc).__name__+str(getattr(exc,"code",""))
                rows.append([round(t-start,2),name,round((time.perf_counter()-t)*1000),status,i,replay])
                seq+=1
                time.sleep(max(0,period-(time.perf_counter()-t)))
        with ThreadPoolExecutor(clients) as pool:
            jobs=[pool.submit(user,i) for i in range(clients)]
            while not all(j.done() for j in jobs):
                time.sleep(15)
                at=round(time.perf_counter()-start)
                if at//60>len(snapshots_by_time)-1:
                    snapshots_by_time[str(at)]=snapshots()
                    print(at,summary(rows),flush=True)
            for job in jobs:
                job.result()
        rows.sort()
        snapshots_by_time["end"]=snapshots()
        doc=dict(startUtc=stamp,seconds=duration,clients=clients,period=period,replicas=2,
                 series=["offsetSeconds","case","ms","status","client","idempotentReplay"],
                 outcomes=dict(Counter(r[3] for r in rows)),total=summary(rows),samples=rows,
                 snapshots=snapshots_by_time)
        dest.write_text(json.dumps(doc,separators=(",",":"))+"\n",encoding="utf8")
        print(doc["total"],doc["outcomes"])
        assert doc["total"]["success"]==len(rows)
    finally:
        policy(changed["revision"],original["config"])
        configure(canary,"STOP",1)


if __name__=="__main__":
    main(int(sys.argv[1]),Path(sys.argv[2]))
