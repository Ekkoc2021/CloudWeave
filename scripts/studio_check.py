"""Disposable loopback lab only. Performs real HTTP, no provider or business credentials."""
import argparse
import json
import math
from pathlib import Path
from time import perf_counter
from urllib.request import urlopen
from access_check import ADMIN, MEMBERS, OTHER, TAG, VIEWER, profile, request, rotate, save, scope, start
from capability_check import REG, fixture, proposal, review, skill, version
from resilience_check import app, model
from smoke import BASE

HTTP="/admin/http-tools"
ID={"workOrderId":"WO-21","page":"2"}
BUNDLE={**ID,"filter":'{"regions":["west"]}'}
OUTPUT={"type":"object","properties":{"answer":{"type":"string","minLength":1}},
        "required":["answer"],"additionalProperties":False}
SPEC={"openapi":"3.0.3","servers":[{"url":"https://ignored.invalid/"}],"paths":{
    "/tickets/{workOrderId}":{"get":{"parameters":[
        {"in":"path","name":"workOrderId","required":True,"schema":{"type":"string"}},
        {"in":"query","name":"page","required":True,"schema":{"type":"integer","minimum":1,"maximum":5}}]}},
    "/search":{"post":{"requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Bundle"}}}}}},
    "/unlisted":{"get":{}}}}
SCHEMA={"type":"object","additionalProperties":False,"required":["workOrderId","page","filter"],
        "properties":{"workOrderId":{"type":"string"},"page":{"type":"integer","minimum":1,"maximum":5},
            "filter":{"type":"object","additionalProperties":False,"required":["regions"],
                "properties":{"regions":{"type":"array","maxItems":3,"items":{"type":"string"}}}}}}
SPEC["components"]={"schemas":{"Bundle":SCHEMA}}

def count():
    import os
    port = 18197 if os.getenv("CW_EXTRA_LAB")=="1" else 18196
    with urlopen(f"http://127.0.0.1:{port}/count",timeout=3) as r:
        return json.load(r)

def provision():
    request(HTTP,token=VIEWER,status=403)
    assert not request(HTTP,token=OTHER)
    maker=MEMBERS+"/studio-"+TAG
    save(maker,profile(scope(),"ADMIN"))
    admin=rotate(maker)
    initial=count()
    plans=request(HTTP+"/preview",dict(source=json.dumps(SPEC)))
    assert len(plans)==2 and not any(r["issue"] for r in plans), plans
    wrong=json.dumps(SPEC).replace("#/components/schemas/Bundle","https://ignored.invalid/schema")
    assert any(r["issue"] for r in request(HTTP+"/preview",dict(source=wrong)))
    assert initial==count()
    fields={}
    for route in plans:
        name=route["remote"]
        alias="biz_"+name
        fields[alias]=route["schema"]
        body=dict(proposal=proposal(name,server="biz",reconnect=False),schema=fields[alias],pointer="/data")
        request(HTTP+"/registrations",{**body,"proposal":proposal("unknown",server="biz")},status=403)
        assert request(HTTP+"/registrations",body,token=admin)["status"]=="PENDING"
        assert alias not in request("/admin/tools")
        review(alias,"APPROVED",token=admin,status=403)
        review(alias,"APPROVED")
        assert alias in request("/admin/tools")
    fixture("normal")
    remote=request("/admin/mcp/servers/combo/tools")["items"]
    assert len(remote)==1 and remote[0]["parameter"]=="workOrderId",remote
    fields["combo_lookup_bundle"]=remote[0]["schema"]
    request(REG,proposal("lookup_bundle",server="combo"),token=admin)
    fixture("drift")
    review("combo_lookup_bundle","APPROVED",status=409)
    fixture("normal")
    review("combo_lookup_bundle","APPROVED")
    print("PASS OpenAPI preview without network, ACL, 2 HTTP + nested MCP, approval and drift")
    return fields

def setup(fields):
    ref=model("no-tool",tools=True)
    agents={}
    for label,alias in (("http_get","biz_ticket"),("http_json","biz_bundle"),("mcp","combo_lookup_bundle"),
                        ("routed","biz_bundle"),("deferred","biz_bundle")):
        routes=[]
        if label in ("routed","deferred"):
            for i in range(2):
                name=label+str(i)+"-"+TAG
                mode="ON_DEMAND" if i and label=="deferred" else "INLINE"
                version(name,skill([alias],loading=mode,search=mode=="ON_DEMAND"))
                routes.append(dict(ref=name+"@1",any=[] if not i else ["专线"]))
        config=dict(input=fields[alias],output=OUTPUT,template="工单 {{input.workOrderId}} · {{message}}",skills=routes)
        key=app(label,ref,None,mode="COMPOSED",tools=[alias],requiredTools=[alias],
                inputNames=list(fields[alias]["properties"]),studio=config)
        agents[label]=key
    return agents

def turn(key,inputs,message="STUDIO21 专线",expected="completed",token=ADMIN):
    run=start(token,key,message,inputs=inputs)
    path="/v1/runs/"+run["runId"]
    events=request(path+"/events",token=token)
    result=request(path,token=token)
    assert result["status"]==expected,(key,result.get("error"),events[-1]["type"])
    assert [e["seq"] for e in events]==list(range(1,len(events)+1))
    assert events[-1]["type"]=="run."+expected
    deltas=[f["text"] for f in events if f["type"]=="answer.delta"]
    if expected=="completed":
        assert json.loads(result["answer"])=={"answer":"OK [1]"} and deltas==[result["answer"]]
    else:
        assert not deltas
    return events,result

def validate(agents):
    key=agents["deferred"]
    path="/admin/agents/"+key
    spec=request(path)["spec"]
    sample=dict(message="STUDIO21 专线",inputs=BUNDLE)
    before=count()
    check=dict(sample=sample,spec=spec)
    request(path+"/preflight",check,token=VIEWER,status=403)
    preview=request(path+"/preflight",check)
    assert len(preview["skills"])==2 and "WO-21" in preview["userMessage"] and count()==before
    for invalid in ({**BUNDLE,"page":"9"},ID,{**BUNDLE,"filter":'{"regions":[],"extra":1}'}):
        start(ADMIN,key,inputs=invalid,status=400)
    who=MEMBERS+"/limited-"+TAG
    save(who,profile(scope([key],objects=["biz_bundle/WO-21"])))
    member=rotate(who)
    start(member,key,inputs={**BUNDLE,"workOrderId":"WO-22"},status=403)
    turn(key,BUNDLE,"STUDIO21 TAMPER",expected="failed")
    assert count()==before
    meta=request("/v1/agents/"+key+"/contract",token=member)
    assert meta["output"]==OUTPUT and "instructions" not in meta and "skills" not in meta
    request("/v1/agents/"+key+"/contract",token=OTHER,status=404)
    events,_=turn(key,BUNDLE,token=member)
    assert not any(f["type"].startswith("studio.") for f in events)
    events,_=turn(key,BUNDLE)
    assert [f["name"] for f in events if f["type"]=="studio.tool"]==["load_skill","search_tools","biz_bundle"]
    events,_=turn(key,BUNDLE,"STUDIO21 普通")
    assert [f["name"] for f in events if f["type"]=="studio.tool"]==["biz_bundle"]
    _,failed=turn(key,BUNDLE,"STUDIO21 MALFORMED",expected="failed")
    assert failed["error"]["code"]=="OUTPUT_CONTRACT"
    assert count()==before+4
    from workflow_check import publish,call,start as launch,wait
    flow=publish("workbench",[call("query",key)])
    joined=wait(launch(flow,"STUDIO21 专线",inputs=BUNDLE)["id"])
    assert json.loads(joined["output"])["answer"]=="OK [1]"
    print("PASS workflow dispatch, pinned agent and structured result")
    print("PASS no draft dispatch, denied object, exact args, nested validation, route/load/search, invalid output withheld")

def compare(agents,output,rounds=24):
    labels=list(agents)
    samples={name:[] for name in labels}
    for i in range(-3,rounds):
        for k in labels[i%len(labels):]+labels[:i%len(labels)]:
            at=perf_counter()
            events,_=turn(agents[k],ID if k=="http_get" else BUNDLE)
            elapsed=round((perf_counter()-at)*1000,3)
            calls=[e["name"] for e in events if e["type"]=="studio.tool"]
            assert len(calls)==(3 if k=="deferred" else 1)
            if i>=0:samples[k].append({"ms":elapsed,"calls":calls,"events":len(events)})
    for name,values in samples.items():
        times=sorted(s["ms"] for s in values)
        print(name,len(values),times[math.ceil(len(times)*.5)-1],times[math.ceil(len(times)*.95)-1])
    if output:
        import hashlib
        jar=next((Path(__file__).resolve().parents[1]/"server/target").glob("cloudweave-server-*.jar"))
        with output.open("x",encoding="utf8") as f:
            json.dump(dict(synthetic=True,warmup=3,rounds=rounds,jarSha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
                           samples=samples),f,indent=2)
            f.write("\n")

if __name__=="__main__":
    if BASE!="http://127.0.0.1:8186":raise SystemExit("Requires disposable local lab")
    parser=argparse.ArgumentParser()
    parser.add_argument("--output",type=Path)
    parser.add_argument("--quick",action="store_true")
    opts=parser.parse_args()
    fields=provision()
    agents=setup(fields)
    validate(agents)
    compare(agents,opts.output,2 if opts.quick else 30)
    review("biz_ticket","REVOKED")
    assert "biz_ticket" not in request("/admin/tools")
    start(ADMIN,agents["http_get"],inputs=ID,status=403)
    print("PASS revocation")
