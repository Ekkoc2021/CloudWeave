"""Two separate invocations around a full JVM restart. Only synthetic run IDs go to disk."""
import json
import sys
import time
from pathlib import Path
from workflow_check import (SCHEDULE, ROOT, model, app, call, node, publish, start, decision,
                            request, TAG, wait, manager)


def evidence(task):
    trace = request("/v1/runs/"+task["runId"]+"/trace")
    return dict(run=task["runId"], tokens=task["tokens"], calls=task["calls"],
                steps=[s["stage"] or s["kind"] for s in trace["steps"]])


def prepare(path):
    ticket = app("ticket", model("no-tool",tools=True), None, mode="AGENT",
                 tools=["lookup_ticket"],requiredTools=["lookup_ticket"],inputNames=["workOrderId"])
    ok = app("writer",model("ok"),None)
    nodes = [call("ticket",ticket,"TICKET_CHECK","gate"), node("gate","CHECKPOINT","write"),
             call("write",ok)]
    key = publish("restart",nodes,timeout=3600)
    rid = start(key, inputs={"workOrderId":"WO-21"})["id"]
    state = wait(rid,"PAUSED")
    first = evidence(state["tasks"][0])
    print("first checkpoint",first["steps"],first["calls"])
    assert first["calls"]==2 and any("tool" in s.lower() for s in first["steps"])
    # Publishing a new app and a new workflow cannot replace an active run's release.
    api = "/admin/agents/"+ok
    spec = dict(name="new",description="pinned release test",mode="CHAT",instructions="test",modelRef=model("always-down"),
                historyTurns=0,topK=3,timeoutSeconds=15)
    request(api,dict(expectedRevision=1,spec=spec),"PUT")
    request(api+"/publish",dict(revision=2))
    publish("restart",nodes,revision=1,timeout=3600)
    start(key,status=409)
    hold = publish("timer",[node("pause","CHECKPOINT","tail"), call("tail",ok)],timeout=1800)
    job = "clock-"+TAG
    body = dict(ref=hold+"@1",cron="0 * * * * *",input=dict(message="test"),enabled=True,expectedVersion=0)
    request(SCHEDULE,token=manager(),status=403)
    request(SCHEDULE+"/"+job,dict(body,cron="* * * * * *"),"PUT",status=400)
    request(SCHEDULE+"/"+job,body,"PUT")
    request(SCHEDULE+"/"+job,body,"PUT",status=409)
    path.write_text(json.dumps(dict(rid=rid,first=first,job=job)),"utf-8")
    print("PASS paused after tool, changed two releases, stale start blocked, UTC schedule saved")


def verify(path):
    data = json.loads(path.read_text("utf-8"))
    rid, job = data["rid"], data["job"]
    paused = wait(rid,"PAUSED")
    decision(paused["execution"],"RESUME")
    done = wait(rid)
    old = next(t for t in done["tasks"] if t["node"]=="ticket")
    assert len(done["tasks"])==2 and evidence(old)==data["first"]
    assert done["output"]=="OK [1]" and done["execution"]["ref"].endswith("@1")
    print("PASS both JVMs restarted, same child/steps/model calls/tokens, old pinned app succeeded")
    end = time.monotonic()+135
    while True:
        row = next(r for r in request(SCHEDULE) if r["job_key"]==job)
        if row["last_result"]=="SKIP_ACTIVE":
            break
        assert time.monotonic()<end, row["last_result"]
        time.sleep(2)
    timer = wait(row["last_run"],"PAUSED")
    assert len([r for r in request(ROOT[:-1]) if r["ref"]==row["flow_ref"]])==1
    decision(timer["execution"],"CANCEL")
    request(SCHEDULE+"/"+job+"?version=1",method="DELETE")
    request(SCHEDULE+"/"+job+"?version=1",method="DELETE",status=409)
    assert not next(r for r in request(SCHEDULE) if r["job_key"]==job)["enabled"]
    print("PASS timer fired once, concurrent repeat skipped, schedule disabled with version guard")


if __name__=="__main__":
    {"prepare":prepare,"verify":verify}[sys.argv[1]](Path(sys.argv[2]))
