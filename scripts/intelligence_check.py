"""Disposable loopback integration. Requires model_fixture, http_fixture and test-studio deployment."""
import argparse
import os
import json
import uuid
from pathlib import Path
from time import perf_counter

from access_check import ADMIN, MEMBERS, OTHER, TAG, profile, request, rotate, save, scope, start, finish
from capability_check import proposal, review, skill, version
from resilience_check import app, model
from smoke import BASE
from studio_check import HTTP, count

INPUT = dict(workOrderId="WO-21", account="C-9", filter='{"regions":["west","east"]}')
GRANTS = ["biz_joint/WO-21", "biz_joint/account:C-9", "biz_joint/region:west", "biz_joint/region:east"]
REF = "#/components/schemas/"
BASE_FIELDS = dict(type="object", required=["workOrderId", "account"],
                   properties=dict(workOrderId=dict(type="string"), account=dict(type="string")))
FILTER = dict(type="object", required=["filter"], properties=dict(filter=dict(
    type="object", required=["regions"], properties=dict(regions=dict(
        type="array", maxItems=4, items=dict(type="string"))))))
SCHEMAS = {"Request":{"$ref":REF+"Body"}, "Body":{"allOf":[{"$ref":REF+"Base"}, FILTER]}, "Base":BASE_FIELDS}
DOC = {"openapi":"3.1.0","components":{"schemas":SCHEMAS},"paths":{"/joint":{"post":{
    "requestBody":{"content":{"application/json":{"schema":{"$ref":REF+"Request"}}}}}}}}
MODES = ("KEYWORD","VECTOR","HYBRID")


def provision():
    maker = MEMBERS+"/joint-"+TAG
    save(maker,profile(scope(),"ADMIN"))
    owner = rotate(maker)
    before = count()
    routes = request(HTTP+"/preview",dict(source=json.dumps(DOC)))
    assert len(routes)==1 and routes[0]["joint"]=={"account":"/account","region":"/filter/regions/*"}
    schema = routes[0]["schema"]
    assert set(schema["required"])==set(INPUT) and count()==before
    config = proposal("joint",server="biz",purpose="抢修进展查询",reconnect=False)
    payload = dict(proposal=config, schema=schema,pointer="/data")
    request(HTTP+"/registrations",dict(payload,schema=BASE_FIELDS|{"additionalProperties":False}),token=owner,status=400)
    request(HTTP+"/registrations",payload,token=owner)
    review("biz_joint","APPROVED")
    print("PASS local ref chain, allOf, mandatory ACL paths, independent approval")


def user(label,keys,objects,limit=2):
    path = MEMBERS+"/"+label+"-"+TAG
    save(path,profile(scope(keys,objects=objects),maxInFlight=limit))
    return rotate(path)


def events(key,message,inputs=None,token=ADMIN,expected="completed"):
    run = start(token,key,message,inputs=inputs)
    result = request("/v1/runs/"+run["runId"]+"/events",token=token)
    assert result[-1]["type"]=="run."+expected,(key,result[-1])
    assert [row["seq"] for row in result]==list(range(1,len(result)+1))
    return result


def joint(chat):
    key = app("multiobj",chat,None,mode="AGENT",tools=["biz_joint"],requiredTools=["biz_joint"],inputNames=list(INPUT))
    before = count()
    for i in range(len(GRANTS)):
        token = user("missing"+str(i),[key],GRANTS[:i]+GRANTS[i+1:])
        start(token,key,"S22",inputs=INPUT,status=403)
    token = user("complete",[key],GRANTS)
    start(token,key,"S22",inputs=dict(INPUT,filter='{"regions":[]}'),status=403)
    start(token,key,"S22",inputs=dict(INPUT,filter='{"regions":["west","other"]}'),status=403)
    events(key,"S22 ALTER22",INPUT,token,"failed")
    assert count()==before
    events(key,"S22",INPUT,token)
    assert count()==before+1
    print("PASS four individual denials, empty set, mixed ACL, changed model argument, one authorized HTTP call")
    return key


def delegate(chat,child):
    release = request("/v1/agents/"+child+"/contract")["releaseId"]
    binding = dict(agent=child,release=release,fields=list(INPUT),purpose="派发抢修进度复核，只读")
    settings = dict(mode="AGENT",inputNames=[*INPUT,"internal"],tools=["delegate_agent"],
                    requiredTools=["delegate_agent"],studio=dict(delegate=binding))
    key = app("handoff",chat,None,**settings)
    before = count()
    limited = user("parentonly",[key],GRANTS)
    start(limited,key,"S22",inputs=INPUT,status=403)
    full = user("both",[key,child],GRANTS)
    events(key,"S22 ALTER22",INPUT,full,"failed")
    events(key,"S22",INPUT,user("single",[key,child],GRANTS,1),"failed")
    assert count()==before
    payload = dict(message="S22",inputs=dict(INPUT,internal="DO_NOT_FORWARD"))
    headers = {"Idempotency-Key":uuid.uuid4().hex}
    def submit():
        return request("/v1/agents/"+key+"/runs",payload,token=full,status=202,**headers)
    root = submit()
    path = "/v1/runs/"+root["runId"]
    frames = request(path+"/events",token=full)
    assert frames[-1]["type"]=="run.completed",frames[-1]
    receipt, = [e for e in frames if e["type"]=="agent.dispatched"]
    assert receipt["releaseId"]==release and receipt["runId"]==root["runId"]
    sub = receipt["childRunId"]
    assert sub != root["runId"]
    assert finish(full,{"runId":sub})["agentKey"]==child
    request("/v1/runs/"+sub,token=OTHER,status=404)
    assert submit()["runId"]==root["runId"] and count()==before+1
    nested = dict(binding,agent=key,release=request("/v1/agents/"+key+"/contract")["releaseId"])
    app("recursive",chat,None,expected=400,**dict(settings,studio=dict(delegate=nested)))
    from workflow_check import publish, call, start as launch, wait
    flow = publish("handoff",[call("dispatch",key)])
    assert wait(launch(flow,"S22",inputs=INPUT)["id"])["output"]=="OK [1]"
    print("PASS handoff, projection, idempotency, no nesting, caller concurrency, cross project, workflow")


def plan(ref,mode,tools=False):
    if mode=="KEYWORD":
        return None
    return dict(embeddingRef=ref,skills="KEYWORD" if tools else mode,tools=mode if tools else "KEYWORD",
                minScore=.72,skillTopK=1,toolTopK=1,keywordFallback=True)


def skills():
    routes=[]
    for label,word in [("fix","抢修"),("pay","计费")]:
        key=label+"-"+TAG
        version(key,skill([],name=word,summary=word+"业务",instructions="S22 "+word+"流程"))
        routes.append(dict(ref=key+"@1",any=[word]))
    return routes


def setup(chat,vector):
    routes = skills()
    group = {}
    search = "picker-"+TAG
    version(search,skill(["biz_joint","current_date"],search=True))
    for i,mode in enumerate(MODES):
        group[mode] = (app("route"+str(i),chat,None,studio=dict(skills=routes,discovery=plan(vector,mode))),
            app("find"+str(i),chat,None,mode="AGENT",inputNames=list(INPUT),
                tools=["biz_joint","current_date"],skillRef=search+"@1",studio=dict(discovery=plan(vector,mode,True))))
    return group


def compare(agents,rounds,path):
    queries=[("抢修","fix"),("复通","fix"),("计费","pay"),("月租","pay"),("天气",""),("降雨","")]
    rows=[]
    for i in range(-1,rounds):
        for j,(word,goal) in enumerate(queries):
            for offset in range(3):
                mode=MODES[(i+j+offset)%3]
                for side in (0,1):
                    if side and word not in ("抢修","复通","天气"):
                        continue
                    since=perf_counter()
                    stream=events(agents[mode][side],"S22 "+word,INPUT if side else None)
                    elapsed=round((perf_counter()-since)*1000,3)
                    if side:
                        output=[e["name"] for e in stream if e["type"]=="studio.tool"]
                        assert output[0]=="search_tools" and len(output)<=2
                        predicted="fix" if output[-1]=="biz_joint" else ""
                        assert output[-1] in ("search_tools","biz_joint")
                    else:
                        refs=next(e["skills"] for e in stream if e["type"]=="studio.prepare")
                        predicted=refs[0].split("-")[0] if refs else ""
                    expected="" if mode=="KEYWORD" and word in ("复通","月租") else goal
                    assert predicted==expected,(mode,word,side,predicted,expected)
                    if i>=0:
                        rows.append(dict(mode=mode,side=("skill","tool")[side],word=word,goal=goal,hit=predicted,ms=elapsed))
    print("PASS rotated skill and tool comparisons",len(rows))
    if path:
        with path.open("x",encoding="utf8") as f:
            json.dump(dict(synthetic=True,warmup=1,rounds=rounds,rows=rows),f,ensure_ascii=False,indent=2)
    key=agents["HYBRID"][1]
    token=user("hidden",[key],["current_date"])
    before=count()
    events(key,"S22 复通",INPUT,token)
    assert count()==before
    failover=events(agents["VECTOR"][0],"S22 ROUTE_DOWN 抢修")
    assert any(e["type"]=="studio.fallback" for e in failover)
    assert next(e["skills"] for e in failover if e["type"]=="studio.prepare")[0].startswith("fix-")
    print("PASS unauthorized tool hidden before discovery and transient vector failure fallback")


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--reuse",action="store_true")
    parser.add_argument("--quick",action="store_true")
    parser.add_argument("--output",type=Path)
    args=parser.parse_args()
    if (BASE != "http://127.0.0.1:8186" and not (BASE == "http://127.0.0.1:58900" and os.getenv("CW_SOAK") == "isolated")):
        raise SystemExit("Disposable lab only")
    if not args.reuse:
        provision()
    chat=model("no-tool",tools=True)
    child=joint(chat)
    delegate(chat,child)
    compare(setup(chat,model("index-only")),1 if args.quick else 5,args.output)
