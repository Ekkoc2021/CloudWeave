"""Write only to a disposable test project with both replicas and model_fixture."""
from smoke import request, ADMIN, VIEWER, OTHER, TAG, BASE as ORIGIN
import os
from resilience_check import app, model, policy, begin
from concurrent.futures import ThreadPoolExecutor
import datetime as dt
import json
import time
import uuid
import urllib.request
import urllib.error

BASE = "/admin/governance"
# In the seven-domain rehearsal both requests intentionally hit the same gateway.
# This exercises idempotency and quota races, without claiming replica failover.
PORTS = {
    "http://127.0.0.1:58900": (58900, 58900),
    "http://127.0.0.1:18357": (18357, 18358),
}.get(ORIGIN, (8186, 8187))
PRICES = {"lab/" + k: dict(input=1000, output=3000) for k in [
    "ok", "transient", "once", "always-down", "latency", "auth", "no-tool", "blank"]}
PRICES["lab-vector/index-only"] = dict(input=500, output=0)


def config(body, **changes):
    return request(BASE, dict(expectedRevision=request(BASE)["revision"], enabled=True,
                              config={**body, **changes}), "PUT")


def submit(port, agent, message, idem=None, conversation=None):
    payload = dict(message=message, conversationId=conversation)
    url = f"http://127.0.0.1:{port}/v1/agents/{agent}/runs"
    headers = {"Idempotency-Key": idem or uuid.uuid4().hex, "Content-Type": "application/json",
               "Authorization": "Bearer " + ADMIN}
    try:
        response = urllib.request.urlopen(urllib.request.Request(
            url, data=json.dumps(payload).encode(), headers=headers), timeout=30)
    except urllib.error.HTTPError as e:
        response = e
    with response:
        return response.status, json.load(response)


def wait_result(rid):
    path = "/v1/runs/" + rid
    request(path + "/events")
    return request(path), request(path + "/trace")


def assert_run(agent, code=None, message=None):
    rid = begin(agent, message or uuid.uuid4().hex)
    run, trace = wait_result(rid)
    assert run["status"] == ("failed" if code else "completed"), (run.get("error"),trace)
    if code:
        assert run["error"]["code"] == code, run["error"]
    return run, trace


def statement():
    return request(BASE + "/statement?day=" + dt.datetime.now(dt.timezone.utc).date().isoformat())


def main():
    if (not __debug__ or os.getenv("CW_SOAK") != "isolated"
            or os.getenv("CW_TEST_URL") != f"http://127.0.0.1:{PORTS[0]}"):
        raise SystemExit("Set CW_SOAK=isolated and the first disposable replica URL explicitly")
    original = request(BASE)
    q = dict(original["config"], prices=PRICES)
    request(BASE, token=VIEWER, status=403)
    request(BASE+"/overview", token=VIEWER, status=403)
    request(BASE+"/metrics",token=VIEWER,status=403)
    request(BASE+"/overview?minutes=0", status=400)
    request(BASE, dict(expectedRevision=original["revision"], enabled=True, config=q),
            "PUT", token=VIEWER, status=403)
    request(BASE, dict(expectedRevision=original["revision"], enabled=True, config=dict(q,qps=0)),
            "PUT", status=400)
    other = request(BASE,token=OTHER)
    try:
        revision = config(q)["revision"]
        request(BASE,dict(expectedRevision=revision-1,enabled=True,config=q),"PUT",status=409)
        assert request(BASE,token=OTHER)==other
        ok, down, slow, once = [model(k) for k in ("ok","always-down","latency","once")]
        backup = policy("rescue",[ok],attempts=2,threshold=2)
        primary = app("gov-ok",ok,None)
        fallback = app("gov-fallback",down,backup)
        lazy = app("gov-latency",slow,None)
        run, tr = assert_run(primary, message="DO_NOT_EXPOSE_"+TAG)
        assert TAG not in str(tr.get("steps")) and "DO_NOT_EXPOSE_" not in str(tr)
        # Admin probes use the same ledger even though they do not create runs.
        probe="/admin/models/"+ok+"/probe"
        assert request(probe,{})["status"]=="OK"
        entries=statement()["entries"]
        rows=[r for r in entries if r["origin"]=="PROBE" and r["revision"]==revision]
        assert len(rows)==1 and rows[0]["basis"]=="REPORTED" and rows[0]["cost_nano"]==12000,rows
        bill=tr["usage"][0]
        assert (bill["input_tokens"],bill["output_tokens"],bill["basis"])==(3,3,"REPORTED"),bill
        request("/v1/runs/"+run["runId"]+"/trace",token=OTHER,status=404)
        print("PASS ACL, version conflict, pricing, non-sensitive trace")
        # Keep exactly 2–3 cents of headroom above earlier test charges.
        cap=statement()["counterNano"]//10000000+3
        config(q,allowDowngrade=True,dailyCents=cap,prices={**PRICES,"lab/always-down":dict(input=900000,output=900000)})
        _,tr=assert_run(fallback)
        assert [r["decision"] for r in tr["usage"]]==["COST_LIMIT","DOWNGRADE"],tr
        config(q,dailyCents=cap,prices={"lab/ok":PRICES["lab/ok"]},allowDowngrade=True)
        _,tr=assert_run(fallback,"PRICE_MISSING")
        assert len(tr["usage"])==1
        config(q,tpm=1)
        assert request(probe,{},status=429)["code"]=="TPM_LIMIT"
        _,tr=assert_run(primary,"TPM_LIMIT")
        assert tr["usage"][0]["basis"]=="NONE"
        assert request(BASE+"/overview")["alerts"]
        headers={"Authorization":"Bearer "+ADMIN}
        with urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{PORTS[1]}"+BASE+"/metrics",headers=headers), timeout=10) as r:
            metrics=r.read().decode()
        assert "cloudweave_usage_tpm " in metrics and "cloudweave_alerts " in metrics
        assert TAG not in metrics and "DO_NOT_EXPOSE_" not in metrics
        assert all(line.startswith("# TYPE ") or line.startswith("cloudweave_") for line in metrics.splitlines())
        print("PASS cost downgrade, no bypass of missing price or TPM, alert")
        config(q,consecutiveFailLimit=1)
        _,tr=assert_run(fallback,"FAILURE_LIMIT")
        assert len(tr["usage"])==1 and tr["usage"][0]["basis"]=="ESTIMATED"
        config(q,minAnswerChars=9)
        assert_run(primary,"LOW_OUTPUT")
        config(q,idleSeconds=1)
        assert_run(lazy,"IDLE_TIMEOUT")
        print("PASS failure guard, unreported reservation, short output and idle termination")
        config(q,concurrent=1)
        with ThreadPoolExecutor(8) as executor:
            burst=list(executor.map(lambda n:submit(PORTS[n%2],lazy,"parallel"),range(8)))
        assert sorted(s for s,_ in burst)==[202]+[429]*7,burst
        live=next(x for s,x in burst if s==202)
        request("/v1/knowledge-bases/no-base/search",dict(query="same pool"),status=429)
        request("/v1/runs/"+live["runId"]+"/cancel",{},status=200)
        config(q)
        time.sleep(1.1)
        config(q,qps=1)
        idem=uuid.uuid4().hex
        with ThreadPoolExecutor(4) as executor:
            group=list(executor.map(lambda p:submit(p,primary,"dedup",idem),PORTS*2))
        assert all(s==202 for s,_ in group) and len(set(x["runId"] for _,x in group))==1,group
        assert submit(PORTS[1],primary,"reject")[1]["code"]=="QPS_LIMIT"
        _,tr=wait_result(group[0][1]["runId"])
        assert len(tr["usage"])==1
        config(q,qps=1,rpm=1)
        time.sleep(1.1)
        assert submit(PORTS[0],primary,"reject")[1]["code"]=="RPM_LIMIT"
        print("PASS 8 concurrent requests, member/search sharing, replay, QPS, RPM")
        config(q)
        queued=app("bounded",model("no-tool",tools=True),None,mode="AGENT",tools=["current_date"])
        config(q,maxSteps=1)
        _,tr=assert_run(queued,"BUDGET_LIMIT","POST_TOOL")
        assert any(s["pressure"]=="FINAL" for s in tr["steps"])
        config(q)
        now=statement()
        assert now["differenceNano"]==0 and now["ledgerNano"]>0,now
        print("PASS loop budget, gradient, UTC daily reconciliation",now["differenceNano"])
    finally:
        config(original["config"])


if __name__=="__main__":
    main()
