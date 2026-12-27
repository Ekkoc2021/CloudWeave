"""Run four clients across two JVMs without any concurrent policy changes."""
from concurrent.futures import ThreadPoolExecutor
from workflow_check import model, app, publish, node, job, start, wait, request, ROOT, decision
from production_check import alternate
from time import sleep

ok=model("ok")
key=app("race",ok,None)
pair=node("pair","PARALLEL",jobs=[job(key),job(key)],merge="LINES")
flow=publish("contend",[pair])


def task(i):
    if i%2:
        rid=start(flow)["id"]
    else:
        rid=alternate("/v1/workflows/"+flow+"/runs?revision=1",dict(message="parallel"),202)["id"]
    if i%3==0:
        for _ in range(60):
            record=request(ROOT+rid)["execution"]
            if record["status"]=="RUNNING":
                decision(record,"CANCEL")
                result=wait(rid,"CANCELLED")
                assert not any(t["status"] in ("queued","running") for t in result["tasks"])
                return "cancelled"
            if record["status"]!="READY":
                break
            sleep(.03)
    view=wait(rid)
    assert len(view["tasks"])==2 and view["output"]=="OK [1]\nOK [1]"
    assert all(t["calls"]==1 and t["status"]=="completed" for t in view["tasks"])
    return "joined"


with ThreadPoolExecutor(4) as pool:
    outcomes=list(pool.map(task,range(36)))
assert outcomes.count("cancelled")>0
print("PASS 36 parent flows,",outcomes.count("cancelled"),"cancelled,",outcomes.count("joined"),"joined without missed or duplicate branches")
