"""Isolated two-JVM acceptance. Uses the standard loopback fixtures, line-a and line-b."""
from concurrent.futures import ThreadPoolExecutor
import time
import uuid
import json
import urllib.request
import urllib.error

from smoke import BASE, ADMIN, OTHER, VIEWER, TAG, request
from access_check import save, profile, scope, rotate, MEMBERS, finish, start
from resilience_check import app, model
from production_check import alternate
from retrieval_check import plan, config, search, put
from capability_check import setup, turn, fixture, skill, version

LAUNCH="/admin/launch"
GATE="/v1/gateway/runs"


def set_rules(**values):
    old=request(LAUNCH)
    return request(LAUNCH,dict(expectedRevision=old["revision"],enabled=True,
        config={**old["config"],**values}),"PUT")


def routed(token=ADMIN, text="专线", idem=None, code=202, **extra):
    return request(GATE,dict(message=text,**extra),token=token,status=code,
                   **{"Idempotency-Key":idem or uuid.uuid4().hex})


def routes(chat):
    old=request(LAUNCH)
    request(LAUNCH,token=VIEWER,status=403)
    assert not alternate(LAUNCH)["config"]["routes"]
    routed(code=404)
    spare=app("spare",chat,None)
    team=app("team",chat,None)
    peer=app("peer",chat,None)
    hidden=app("hidden",chat,None)
    who="staff-"+TAG
    save(MEMBERS+"/"+who,profile(scope([team,peer,spare])))
    employee=rotate(MEMBERS+"/"+who)
    rules=[dict(channel="KEY",agent=spare),dict(channel="KEY",team="support",agent=team),
           dict(channel="KEY",peer=who,agent=peer)]
    mapping={who:"support"}
    for change in [dict(routes=rules+rules[-1:],teams=mapping),dict(routes=[dict(channel="KEY",agent="absent")]),
                   dict(routes=rules),dict(evidence=dict(overflowChars=128,summaryChars=128))]:
        request(LAUNCH,dict(expectedRevision=old["revision"],enabled=True,
                 config={**old["config"],**change}),"PUT",status=400)
    set_rules(routes=rules,teams=mapping)
    request(LAUNCH,dict(expectedRevision=old["revision"],enabled=True,config=old["config"]),"PUT",status=409)
    routed(OTHER,code=404)
    routed(employee,code=400,team="admin")
    idem=uuid.uuid4().hex
    original=finish(employee,routed(employee,idem=idem))
    assert original["agentKey"]==peer
    set_rules(routes=rules[:-1])
    assert routed(employee,idem=idem)["runId"]==original["runId"]
    routed(employee,idem=idem,text="不同请求",code=409)
    assert finish(employee,routed(employee))["agentKey"]==team
    set_rules(routes=rules[:1])
    assert finish(employee,routed(employee))["agentKey"]==spare
    set_rules(routes=[dict(channel="KEY",peer=who,agent=hidden)])
    routed(employee,code=404)
    set_rules(routes=[dict(channel="BOOTSTRAP",agent=peer)])
    rec=request("/admin/instance")
    try:
        request("/admin/instance",dict(instance=rec["instance"],draining=True),"PUT")
        routed(code=503)
        if BASE != "http://127.0.0.1:58900":
            result=alternate(GATE,dict(message="专线"),202)
            finish(ADMIN,result)
    finally:
        request("/admin/instance",dict(instance=rec["instance"],draining=False),"PUT")
    if BASE == "http://127.0.0.1:58900":
        assert finish(ADMIN, routed())["agentKey"] == peer
    print("PASS route validation, ACL, channel, peer > team > default, idempotency after change, drain")


def limit(rpm=100,tpm=10000,storage=1):
    return dict(rpm=rpm,tpm=tpm,storageMB=storage)


def libraries(chat):
    a,b,c,d=["kb"+s+"-"+TAG for s in "abcd"]
    vector=model("index-only")
    text="INDEX_MARK alpha 首次响应时限 Q15 "+("检查光路后登记工单。"*18)
    for k in (a,b,c,d):
        put(k,"access",text,vector)
    one="single-"+TAG
    multi="multi-"+TAG
    plan(one,config("KEYWORD",hotSeconds=60))
    plan(multi,config("KEYWORD",additionalBases=[b]))
    ref=one+"@1"
    set_rules(libraries={a:limit(2),b:limit(1),c:limit(tpm=1),d:limit(storage=.001)})
    assert search(b,ref,"alpha")["items"]
    assert search(a,multi+"@1","alpha",status=429)["code"]=="KB_RPM_LIMIT"
    # Rejected multi-base query must not consume a slot on a.
    for i in range(2):
        assert search(a,ref,"alpha")["items"]
    assert alternate("/v1/knowledge-bases/"+a+"/search",
        dict(query="alpha",topK=3,retrievalRef=ref),429)["code"]=="KB_RPM_LIMIT"
    assert search(c,ref,"alpha beta gamma",status=429)["code"]=="KB_TPM_LIMIT"
    assert put(c,"new",text,vector,status=429)["code"]=="KB_TPM_LIMIT"
    put(d,"access",text,vector)
    assert put(d,"other",text,vector,status=429)["code"]=="KB_STORAGE_LIMIT"
    assert "Q15" in search(d,ref,"alpha")["items"][0]["excerpt"]
    key=app("evidence",chat,None,mode="RAG",knowledgeBase=a,retrievalRef=ref)
    assert finish(ADMIN,start(ADMIN,key,"alpha"),"failed")["error"]["code"]=="KB_RPM_LIMIT"
    set_rules(libraries={},evidence=dict(overflowChars=96,summaryChars=64))
    hit=finish(ADMIN,start(ADMIN,key,"alpha"))
    location="/v1/sources/"+hit["citations"][0]["sourceId"]
    assert len(request(location)["excerpt"])>96
    request(location,token=OTHER,status=404)
    # Two replicas compete for the two remaining slots. Hot hits obey the same shared window.
    set_rules(libraries={d:limit(3)})
    def race(i):
        port = 58900 if BASE == "http://127.0.0.1:58900" else 8186 + i % 2
        req=urllib.request.Request(f"http://127.0.0.1:{port}/v1/knowledge-bases/{d}/search",
            json.dumps(dict(query="alpha",topK=3,retrievalRef=ref)).encode(),
            {"Authorization":"Bearer "+ADMIN,"Content-Type":"application/json"})
        try:
            with urllib.request.urlopen(req,timeout=12) as res:
                return res.status
        except urllib.error.HTTPError as err:
            assert json.load(err)["code"]=="KB_RPM_LIMIT"
            return err.code
    with ThreadPoolExecutor(6) as pool:
        codes=sorted(pool.map(race,range(8)))
    assert codes==[200]*2+[429]*6,codes
    print("PASS atomic multi-library reservation, cache, RAG run, storage replacement, input tokens, 8-way contention")


def tools():
    alias=setup()
    ref=model("no-tool",tools=True)
    options=dict(mode="AGENT",tools=[alias],requiredTools=[alias],inputNames=["workOrderId"])
    key="budget-"+TAG
    version(key,skill([alias]))
    bound=app("bounded",ref,None,skillRef=key+"@1",**options)
    inline=app("legacy",ref,None,skill="SKILL_MARK 按工单号查询",**options)
    set_rules(skills=dict(nameLayerTokens=1,contentLayerTokens=100))
    assert start(ADMIN,bound,status=422,inputs=dict(workOrderId="WO-21"))["code"]=="SKILL_NAME_LIMIT"
    set_rules(skills=dict(nameLayerTokens=100,contentLayerTokens=1))
    for agent in (bound,inline):
        assert start(ADMIN,agent,status=422,inputs=dict(workOrderId="WO-21"))["code"]=="SKILL_CONTENT_LIMIT"
    set_rules(skills=dict(nameLayerTokens=500,contentLayerTokens=500),mcp=dict(threshold=1,cooldownSeconds=4))
    fixture("drop-call")
    assert turn(ADMIN,bound,"failed")["error"]["code"]=="MCP_UNAVAILABLE"
    assert fixture()["calls"]==1
    assert turn(ADMIN,inline,"failed")["error"]["code"]=="MCP_CIRCUIT_OPEN"
    assert fixture()["calls"]==1
    fixture("normal")
    time.sleep(4.1)
    turn(ADMIN,bound)
    turn(ADMIN,inline)
    assert fixture()["calls"]==2
    print("PASS inline + published skill budgets, open on transport fault, no replay, half-open recovery")


if __name__=="__main__":
    original=request(LAUNCH)["config"]
    try:
        chat=model("ok")
        routes(chat)
        libraries(chat)
        tools()
    finally:
        fixture("normal")
        set_rules(**original)
