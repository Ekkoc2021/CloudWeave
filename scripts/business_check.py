"""Disposable two-node lab only. See verification/16-business.txt for startup and trust boundaries."""
import concurrent.futures
import json
import sys
from functools import cache
import time
import urllib.error
import urllib.request
import uuid

import workflow_check as flow
import memory_check as memory
from access_check import ADMIN, OTHER, VIEWER, TAG, MEMBERS, GRANTS, scope, profile, save, rotate, start, finish
from production_check import alternate, candidate
from resilience_check import model as register_model, app
from retrieval_check import plan, search, config, put
from smoke import request, BASE

model = cache(register_model)


def race(path, token, body, keys):
    def send(pair):
        index, key = pair
        base = BASE if index % 2 == 0 or BASE == "http://127.0.0.1:58900" else "http://127.0.0.1:8187"
        req = urllib.request.Request(base+path, json.dumps(body).encode(), headers={
            "Idempotency-Key": key, "Content-Type": "application/json", "Authorization": "Bearer "+token})
        try:
            with urllib.request.urlopen(req, timeout=15) as response:
                return response.status, key, json.loads(response.read() or b"{}")
        except urllib.error.HTTPError as exc:
            return exc.code, key, {}
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        return list(pool.map(send, enumerate(keys)))


def recipes():
    ref = model("ok")
    key = app("blueprint", ref, None)
    path = "/admin/templates"
    draft = request("/admin/agents/"+key)
    data = dict(source=key, release=draft["activeId"], enabled=True, expectedRevision=0)
    request(path+"/"+key, data, "PUT", token=VIEWER, status=403)
    request(path+"/"+key, data, "PUT")
    request(path+"/"+key, data, "PUT", status=409)
    form = dict(ref=key+"@1", name="专线", target="line-"+TAG, line="云专线")
    request(path+"/apply", form, token=OTHER, status=404)
    created = request(path+"/apply", form)
    assert not created.get("activeId") and created["spec"]["modelRef"] == ref
    request(path+"/apply", form, status=409)
    for preset in ("FIBER", "POLICY", "HANDOVER"):
        args = {} if preset=="HANDOVER" else dict(knowledgeBase="manual")
        f = dict(preset=preset, target=preset.lower()+"-"+TAG, name="规范", line="政企", **args)
        result = request(path+"/apply", f)
        assert not result.get("activeId")
    request(path+"/"+key, dict(data, expectedRevision=1, enabled=False), "PUT")
    request(path+"/apply", dict(form,target="retired-"+TAG), status=409)
    print("PASS three presets, immutable recipe, draft only, no overwrite, cross-project, disabled head")

    member = MEMBERS+"/caller-"+TAG
    rights = scope([key])
    save(member, profile(rights, delegable=True, maxInFlight=8))
    parent = rotate(member)
    def issue():
        return request(GRANTS,dict(rights=rights, seconds=120, singleRun=True),token=parent)["token"]
    old = issue()
    candidate(key, ref)
    request("/admin/agents/"+key+"/publish", dict(revision=2))
    start(old, key, status=409)
    token = issue()
    path = "/v1/agents/"+key+"/runs"
    body = dict(message="run")
    results = race(path,token,body,[uuid.uuid4().hex for _ in range(4)])
    assert sorted(r[0] for r in results)==[202,409,409,409], [r[0] for r in results]
    _, idem, run = next(r for r in results if r[0]==202)
    finish(token, run)
    assert request(path,body,token=token,status=202,**{"Idempotency-Key":idem})["runId"]==run["runId"]
    assert any(g.get("boundRun")==run["runId"] for g in request(GRANTS,token=parent))
    start(token,key,status=409)
    rotate(member,2)
    request("/v1/runs/"+run["runId"]+"/events",token=token,status=401)
    print("PASS release drift, four competing keys, same-key replay, SSE and parent rotation")


def heat():
    kb = "hot-"+TAG
    embed = model("index-only")
    put(kb,"alpha","INDEX_MARK 专线 alpha 处理手册。"*14,embed)
    plan(kb,config("KEYWORD",hotSeconds=60))
    path = "/admin/heat/"+kb
    data = dict(enabled=True,expectedRevision=0,config=dict(cron="*/2 * * * * *",topN=2,hours=24,previewChars=48))
    request(path, data, "PUT",token=VIEWER,status=403)
    request(path, dict(data,config=dict(data["config"],cron="x")), "PUT",status=400)
    request(path,data,"PUT",status=204)
    request(path,data,"PUT",status=409)
    request(path,token=VIEWER,status=403)
    assert not request(path,token=OTHER)
    a,b = [search(kb,kb+"@1","alpha") for _ in range(2)]
    assert a["items"]==b["items"] and a["items"]
    request(path+"/refresh",{},status=204)
    items = alternate(path)
    assert len(items)==1 and items[0]["hits"]==2 and len(items[0]["preview"])==48,items
    search(kb,kb+"@1","alpha")
    for _ in range(18):
        if request(path)[0]["hits"]==3:
            break
        time.sleep(.45)
    assert request(path)[0]["hits"]==3
    put(kb,"alpha","INDEX_MARK 新修订 alpha。"*16,embed)
    assert not alternate(path)
    search(kb,kb+"@1","alpha")
    request(path+"/refresh",{},status=204)
    assert request(path)[0]["hits"]==1
    request(path,dict(data,expectedRevision=1,enabled=False),"PUT",status=204)
    assert not alternate(path)
    print("PASS heat cold/cache, scheduled/manual, ACL, revision invalidation, disable")


def tickets():
    chat = app("worker",model("ok"),None)
    base = "/admin/dispatches"
    request(base,token=VIEWER,status=403)
    def observe(fid,state):
        end=time.monotonic()+25
        while time.monotonic()<end:
            r=next(d for d in alternate(base) if d["flow_id"]==fid)
            if r["state"]==state:
                return r
            time.sleep(.3)
        raise AssertionError((state,r))
    def counters(r):
        with urllib.request.urlopen("http://127.0.0.1:18191/counts/"+r["id"],timeout=3) as c:
            return json.load(c)
    for case in ("DROP","REJECT","UNKNOWN"):
        target = "WO-"+case+"-"+TAG.upper()
        path = MEMBERS+"/field-"+case.lower()+"-"+TAG
        save(path,profile(scope([chat],objects=["dispatch_ticket/"+target]),"ADMIN"))
        caller = rotate(path)
        action = dict(kind="DISPATCH_TICKET",target=target,version=7)
        nodes = [flow.call("check",chat,next="approve"),
                 flow.node("approve","APPROVAL",review="OWNER",effect=action)]
        key = flow.publish("work-"+case.lower(),nodes)
        def prepare():
            return flow.wait(flow.start(key,token=caller)["id"],"APPROVAL",caller)["execution"]
        execution = prepare()
        fid = execution["id"]
        flow.decision(execution,"APPROVE","禁止自批",token=caller,status=403)
        flow.decision(execution,"APPROVE","",status=400)
        flow.decision(execution,"APPROVE","核实线路和目标版本")
        flow.decision(execution,"APPROVE","重复",status=409)
        r=observe(fid,dict(DROP="APPLIED",REJECT="BLOCKED",UNKNOWN="MANUAL")[case])
        assert not any(d["id"]==r["id"] for d in request(base,token=OTHER))
        undo=base+"/"+r["id"]+"/compensate"
        body=dict(version=r["version"],reason="业务方申请撤单")
        request(undo,body,token=caller,status=403)
        if case=="DROP":
            flow.decision(prepare(),"APPROVE","该对象版本已派发",status=409)
            statuses=sorted(x[0] for x in race(undo,ADMIN,body,[uuid.uuid4().hex for _ in range(4)]))
            assert statuses==[204,409,409,409],statuses
            r=observe(fid,"COMPENSATED")
            assert counters(r)==dict(write=1,undo=1,read=2),counters(r)
        else:
            request(undo,body,status=409)
            assert counters(r)["write"]==1 and counters(r)["undo"]==0
            if case=="UNKNOWN":
                assert counters(r)["read"]==4
                request(base+"/"+r["id"]+"/verify",body,status=204)
                time.sleep(1.8)
                assert counters(r)["write"]==1 and counters(r)["read"]>4
        print("PASS ticket",case,r["state"],counters(r))


def history():
    ref=model("ok")
    vector=model("index-only")
    results=[]
    for threshold in (-0.1,1.1):
        bad=dict(mode="HYBRID",topK=1,tokens=80,embeddingRef=vector,minSimilarity=threshold)
        memory.template("bad-"+TAG,memory.settings("WINDOW",archive=bad),status=400)
    for test in ("OFF","KEYWORD","HYBRID","FALLBACK"):
        key="past-"+test.lower()+"-"+TAG
        mode="HYBRID" if test=="FALLBACK" else test
        plan=None if test=="OFF" else dict(mode=mode, topK=1,tokens=120,
            embeddingRef=vector if mode=="HYBRID" else None, fallback=test=="FALLBACK")
        memory.template(key,memory.settings("WINDOW",archive=plan))
        agent=app("hist-"+test.lower(),ref,None,historyTurns=1,memoryRef=key+"@1",timeoutSeconds=35)
        for i in range(4):
            old=memory.turn(agent,"INDEX_MARK 城域专线 CWM20"+str(i))
            latest=memory.turn(agent,"本轮只用新消息",old)
            query="MEMORY_READ 城域专线"+(" ROUTE_DOWN" if test=="FALLBACK" else " INDEX_MARK")
            t=time.monotonic()
            result=memory.turn(agent,query,latest)
            elapsed=round((time.monotonic()-t)*1000)
            trace=memory.trace(result)
            hit=result["answer"]=="CWM20"+str(i)
            assert hit==(test!="OFF"),(test,result["answer"],trace)
            assert trace["archiveMode"]==("KEYWORD_FALLBACK" if test=="FALLBACK" else mode),trace
            assert trace["historyTokens"]<=512 and trace["retrieved"]==int(hit)
            results.append(dict(test=test,sample=i,ms=elapsed,assemblyMs=trace["elapsedMs"],hit=hit))
        assert memory.forget(result)["erased"]==3
        request("/v1/runs/"+old["runId"],status=404)
        print("PASS",test,results[-4:])
    if "--record" in sys.argv:
        with open("history16.json","w",encoding="utf8") as out:
            json.dump(results,out,indent=2)


if __name__=="__main__":
    for check in [recipes,heat,tickets,history]:
        if len(sys.argv)==1 or check.__name__ in sys.argv:
            check()
