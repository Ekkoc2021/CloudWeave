"""Run against a disposable two-replica project. Only models from model_fixture are used."""
from smoke import ADMIN, OTHER, VIEWER, request, TAG, BASE as ORIGIN
from resilience_check import app, model, policy
from access_check import MEMBERS, profile, scope, save, rotate, grant
from concurrent.futures import ThreadPoolExecutor
import json
import time
import urllib.request
import urllib.error
import uuid

ADMIN_PATH="/admin/workflows/"
ROOT="/v1/workflow-runs/"
REVIEW="/admin/workflow-reviews"
SCHEDULE="/admin/workflow-schedules"


def job(agent,task=""):
    return dict(agent=agent,task=task)


def node(key,kind="AGENT",next="END",**values):
    return dict(id=key,label=key,kind=kind,input="last",next=next,**values)


def call(name,agent,task="",next="END"):
    return node(name,next=next,jobs=[job(agent,task)])


def plan(nodes,timeout=90):
    return dict(name="线路检查",entry=nodes[0]["id"],nodes=nodes,timeoutSeconds=timeout,
                rationale="Independent line and device checks")


def publish(name,nodes,revision=0,enabled=True,status=200,timeout=90,token=ADMIN):
    key=name+"-"+TAG
    request(ADMIN_PATH+key,dict(expectedRevision=revision,enabled=enabled,config=plan(nodes,timeout)),
            "PUT",status=status,token=token)
    return key


def start(key,prompt="专线故障",token=ADMIN,revision=1,status=202,idem=None,inputs=None):
    return request("/v1/workflows/"+key+"/runs?revision="+str(revision),
             dict(message=prompt,inputs=inputs),token=token,status=status,
             **{"Idempotency-Key":idem or uuid.uuid4().hex})


def wait(rid,state="COMPLETED",token=ADMIN,seconds=45):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        view=request(ROOT+rid,token=token)
        result=view["execution"]
        if result["status"]==state:
            return view
        assert result["status"] in ("RUNNING","READY"), (state,result)
        time.sleep(.12)
    raise TimeoutError(rid)


def decision(record,action,note="",token=ADMIN,status=200):
    return request(ROOT+record["id"]+"/decisions",dict(epoch=record["epoch"],action=action,note=note),
                   token=token,status=status)


def race(record,attempts):
    def respond(item):
        n,(action,token)=item
        origin = ORIGIN if ORIGIN == "http://127.0.0.1:58900" else f"http://127.0.0.1:{8186+n%2}"
        url=origin+ROOT+record["id"]+"/decisions"
        body=json.dumps(dict(epoch=record["epoch"],action=action,note="checked")).encode()
        try:
            with urllib.request.urlopen(urllib.request.Request(url,data=body,headers={
                "Authorization":"Bearer "+token,"Content-Type":"application/json"}),timeout=20) as response:
                return response.status
        except urllib.error.HTTPError as e:
            return e.code
    with ThreadPoolExecutor(len(attempts)) as pool:
        codes=sorted(pool.map(respond,enumerate(attempts)))
    assert codes==[200]+[409]*(len(attempts)-1),codes


def workflow(a,b):
    return [node("route","ROUTE","generic",test="CONTAINS",operand="专线",match="fan"),
            call("generic",b),node("fan","PARALLEL","approval",jobs=[job(a,"WF13:A"),job(b,"WF13:B")],
                                     merge="NUMBERED"),
            node("approval","APPROVAL","pause",review="ADMIN",text="核准线路检查结果"),
            node("pause","CHECKPOINT","summary",text="准备终稿"),
            call("summary",a,"WF13:FINAL")]


def manager():
    path=MEMBERS+"/review-"+TAG
    save(path,profile(scope(),"ADMIN"))
    return rotate(path)


def main():
    ok=model("ok")
    a,b=app("line",ok,None),app("device",ok,None)
    nodes=workflow(a,b)
    key=publish("flow",nodes)
    reviewer=manager()
    publish("flow",nodes,status=409)
    publish("invalid",[call("x",a,next="x")],status=400)
    publish("bad",[call("x",a,next="lost")],status=400)
    publish("denied",nodes,status=403,token=VIEWER)
    start(key,token=OTHER,status=404)
    start(key,token=VIEWER,status=404)
    request(REVIEW,token=VIEWER,status=403)
    assert not any(f["key"]==key for f in request("/v1/workflows",token=VIEWER))
    assert wait(start(key,"套餐")["id"])["output"]=="OK [1]"
    idem=uuid.uuid4().hex
    rid=start(key,idem=idem)["id"]
    assert start(key,idem=idem)["id"]==rid
    start(key,"other",idem=idem,status=409)
    v=wait(rid,"APPROVAL")
    assert len(v["tasks"])==2 and v["output"].index("LINE-101")<v["output"].index("DEVICE-202")
    assert [x["id"] for x in v["points"]]==["route","fan"]
    request(ROOT+rid,token=OTHER,status=404)
    request(ROOT+rid,token=reviewer,status=404)
    decision(v["execution"],"APPROVE",status=403)
    assert any(i["execution"]["id"]==rid and "DEVICE-202" in i["material"] for i in request(REVIEW,token=reviewer))
    race(v["execution"],[("APPROVE",reviewer)]*4)
    paused=wait(rid,"PAUSED")
    assert "checked" in paused["output"]
    decision(paused["execution"],"RESUME",token=reviewer,status=404)
    race(paused["execution"],[("RESUME",ADMIN)]*4)
    done=wait(rid)
    assert done["output"]=="REVIEWED" and sum(x["calls"] for x in done["tasks"])==3,done
    assert [x["runId"] for x in v["tasks"]]==[x["runId"] for x in done["tasks"] if x["node"]=="fan"]
    assert len(done["points"])==5
    print("PASS conditional routes, ordered parallel join, peer review and 4-way duplicate approve/resume")
    request(ROOT+rid,method="DELETE",status=204)
    request(ROOT+rid,status=404)
    for t in done["tasks"]:
        request("/v1/runs/"+t["runId"],status=404)
    start(key,idem=idem,status=409)
    rejected=wait(start(key)["id"],"APPROVAL")
    decision(rejected["execution"],"REJECT",token=reviewer,status=400)
    decision(rejected["execution"],"REJECT","not approved",reviewer)
    assert wait(rejected["execution"]["id"],"REJECTED")["output"] is None
    cancelled=wait(start(key)["id"],"APPROVAL")
    race(cancelled["execution"],[("CANCEL",ADMIN),("REJECT",reviewer)])
    assert request(ROOT+cancelled["execution"]["id"])["execution"]["status"] in ("CANCELLED","REJECTED")
    print("PASS scoped erasure, tombstone, rejection reason, rejection/cancellation race")
    path=MEMBERS+"/runner-"+TAG
    rights=scope([a,b])
    save(path,profile(rights,maxInFlight=1,delegable=True))
    user=rotate(path)
    failed=wait(start(key,token=user)["id"],"FAILED",user)
    assert failed["execution"]["failure"]=="RATE_LIMITED" and not failed["tasks"],failed
    limited=grant(user,scope([a]))
    if isinstance(limited,dict):limited=limited["token"]
    start(key,token=limited,status=403)
    print("PASS all-or-nothing fan-out, member concurrency and delegated caller denied")
    slow=app("sleep",model("latency"),None)
    cancel_key=publish("cancel",[call("slow",slow)])
    before=wait(start(cancel_key)["id"],"RUNNING")
    decision(before["execution"],"CANCEL")
    assert wait(before["execution"]["id"],"CANCELLED")["tasks"][0]["status"]=="cancelled"
    fail=app("broken",model("always-down"),None)
    broken=publish("failure",[node("both","PARALLEL",jobs=[job(a),job(fail)],merge="LINES")])
    bad=wait(start(broken)["id"],"FAILED")
    assert bad["output"] is None and bad["execution"]["failure"]=="MODEL_SERVER"
    timeout=publish("expiry",[node("hold","CHECKPOINT","ok"),call("ok",a)],timeout=5)
    exp=wait(start(timeout)["id"],"PAUSED")
    time.sleep(5.6)
    wait(exp["execution"]["id"],"EXPIRED")
    decision(exp["execution"],"RESUME",status=409)
    print("PASS cancel child, no partial answer on branch failure, expired checkpoint cannot resume")
    ticket=app("ticket",model("no-tool",tools=True),None,mode="AGENT",tools=["lookup_ticket"],
               inputNames=["workOrderId"],requiredTools=["lookup_ticket"])
    secure=publish("sensitive",[call("ask",ticket,"TICKET_CHECK","review"),
                                node("review","APPROVAL",review="ADMIN")])
    private=wait(start(secure,inputs={"workOrderId":"WO-21"})["id"],"APPROVAL")
    assert all(i["execution"]["id"]!=private["execution"]["id"] for i in request(REVIEW,token=reviewer))
    decision(private["execution"],"APPROVE",token=reviewer,status=403)
    acl=MEMBERS+"/acl-"+TAG
    save(acl,profile(scope(objects=["lookup_ticket/WO-21"]),"ADMIN"))
    allowed=rotate(acl)
    assert any(i["execution"]["id"]==private["execution"]["id"] for i in request(REVIEW,token=allowed))
    decision(private["execution"],"APPROVE",token=allowed)
    assert wait(private["execution"]["id"])["output"]
    owner_only=publish("owner",[call("ask",a,next="owner"),node("owner","APPROVAL",review="OWNER")])
    owned=wait(start(owner_only,token=user)["id"],"APPROVAL",user)
    decision(owned["execution"],"APPROVE",token=reviewer,status=403)
    decision(owned["execution"],"APPROVE")
    assert wait(owned["execution"]["id"],token=user)["output"]
    print("PASS mandatory MCP object permission for reviewer, independent owner approval")
    suspended=[node("hold","CHECKPOINT","tail"),call("tail",a)]
    stop=publish("disable",suspended)
    old=wait(start(stop)["id"],"PAUSED")
    publish("disable",suspended,revision=1,enabled=False)
    decision(old["execution"],"RESUME",status=409)
    start(stop,status=409)
    for i in range(30):
        record=next(r for r in request(ROOT[:-1]) if r["id"]==old["execution"]["id"])
        if record["status"]=="FAILED":
            break
        time.sleep(.2)
    assert record["failure"]=="RESOURCE_DISABLED",record
    print("PASS disabled head fences waiting flows and new starts")
    rescue=app("recover","always-down-"+TAG+"@1",
               policy("backup",[ok],attempts=2))
    recovered=publish("fallback",[call("retry",rescue)])
    done=wait(start(recovered)["id"])
    trace=request("/v1/runs/"+done["tasks"][0]["runId"]+"/trace")
    assert [r["outcome"] for r in trace["attempts"]]==["MODEL_SERVER","MODEL_SERVER","OK"]
    from governance_check import BASE,config
    rules=request(BASE)["config"]
    try:
        config(rules,tpm=1)
        limited=wait(start(recovered)["id"],"FAILED")
        assert limited["execution"]["failure"]=="TPM_LIMIT",limited
    finally:
        config(rules)
    print("PASS shared policy retries, fallback billing trace and project TPM fail-closed")


if __name__=="__main__":
    main()
