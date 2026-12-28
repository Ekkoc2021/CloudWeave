"""Negative cases and pool-size comparison. After Studio and Intelligence checks in the extra lab."""
import argparse
import json
from pathlib import Path
from time import perf_counter

from intelligence_check import (ADMIN, TAG, INPUT, BASE, GRANTS, user, plan, model, app, request,
                                 start, events, count, skills)
from governance_check import BASE as QUOTA, PRICES, config, statement
from capability_check import fixture


def mcp(chat):
    fixture("normal")
    key = app("multiple",chat,None,mode="AGENT",tools=["combo_lookup_bundle"],
              requiredTools=["combo_lookup_bundle"],inputNames=["workOrderId","page","filter"])
    grants = ["combo_lookup_bundle/WO-21","combo_lookup_bundle/region:west"]
    token = user("mcpjoint",[key],grants)
    payload = dict(workOrderId="WO-21",page="2",filter='{"regions":["west"]}')
    start(token,key,"STUDIO21",inputs=dict(payload,filter=INPUT["filter"]),status=403)
    start(user("nozone",[key],grants[:1]),key,"STUDIO21",inputs=payload,status=403)
    events(key,"STUDIO21",payload,token)
    print("PASS MCP nested object authorization, partial array and missing grant")


def changed(chat):
    key = app("leaf",chat,None)
    path = "/admin/agents/"+key
    info = request(path)
    ref = dict(agent=key,release=info["activeId"],purpose="异步复查受理状态",fields=[])
    parent = app("pinned",chat,None,mode="AGENT",tools=["delegate_agent"],
                 requiredTools=["delegate_agent"],studio=dict(delegate=ref))
    request(path,dict(expectedRevision=1,spec=dict(info["spec"],description="v2")),"PUT")
    request(path+"/publish",dict(revision=2))
    request("/admin/agents/"+parent+"/preflight",
            dict(spec=request("/admin/agents/"+parent)["spec"],sample=dict(message="S22")),status=409)
    frames = events(parent,"S22",expected="failed")
    assert not any(e["type"]=="agent.dispatched" for e in frames)
    assert frames[-1]["error"]["code"]=="CONFLICT"
    print("PASS child release change stops stale binding at preflight and dispatch")


def limits(chat,vector):
    routes = skills()
    settings = plan(vector,"VECTOR")
    strict = app("strict",chat,None,studio=dict(skills=routes,discovery=dict(settings,keywordFallback=False)))
    frames = events(strict,"S22 ROUTE_DOWN 抢修",expected="failed")
    assert frames[-1]["error"]["code"] in ("EMBEDDING_FAILED","DISCOVERY_OPEN")
    route = app("priced",chat,None,studio=dict(skills=routes,discovery=settings))
    old = request(QUOTA)
    try:
        cap = statement()["counterNano"]//10000000+100
        changed = config(old["config"],dailyCents=cap,prices={"lab/no-tool":PRICES["lab/no-tool"]})
        frames = events(route,"S22 抢修",expected="failed")
        assert not any(e["type"]=="studio.fallback" for e in frames)
        assert frames[-1]["error"]["code"]=="PRICE_MISSING",frames[-1]
    finally:
        if "changed" in locals():
            request(QUOTA,dict(expectedRevision=changed["revision"],enabled=True,config=old["config"]),"PUT")
    print("PASS disabled fallback and missing vector price fail closed, quota restored")


def pools(chat,vector,rounds):
    names = ["biz_joint","current_date"]+[f"other_{i}" for i in range(30)]
    params = dict(mode="AGENT",inputNames=list(INPUT),timeoutSeconds=60)
    spec = dict(discovery=plan(vector,"VECTOR",True))
    agents = {size:app("pool"+str(size),chat,None,tools=names[:size],studio=spec,**params) for size in (2,8,32)}
    draft = request("/admin/agents/"+agents[32])["spec"]
    payload = dict(spec=dict(draft,studio=None),sample=dict(message="S22",inputs=INPUT))
    request("/admin/agents/"+agents[32]+"/preflight",payload,status=400)
    before=count()
    rows=[]
    for i in range(-1,rounds):
        order = list(agents)
        for size in order[i%3:]+order[:i%3]:
            t = perf_counter()
            result = events(agents[size],"S22 复通",INPUT)
            elapsed = round((perf_counter()-t)*1000,3)
            tools = [r["name"] for r in result if r["type"]=="studio.tool"]
            assert tools==["search_tools","biz_joint"],tools
            assert [r["names"] for r in result if r["type"]=="studio.search"]==[["biz_joint"]]
            rows.append(dict(round=i,size=size,ms=elapsed,calls=tools))
    assert count()==before+len(rows)
    token = user("narrowpool",[agents[32]],GRANTS)
    events(agents[32],"S22 复通",INPUT,token)
    assert count()==before+len(rows)+1
    print("PASS 2/8/32 candidates, 1 published schema after ranking, no accidental decoy, member-only subset")
    return rows


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--output",type=Path)
    parser.add_argument("--quick",action="store_true")
    opts=parser.parse_args()
    if BASE!="http://127.0.0.1:8186":
        raise SystemExit("Dedicated loopback lab only")
    chat = model("no-tool",tools=True)
    vector = model("index-only")
    mcp(chat)
    changed(chat)
    samples = pools(chat,vector,2 if opts.quick else 20)
    limits(chat,vector)
    if opts.output:
        with opts.output.open("x",encoding="utf8") as output:
            json.dump(dict(synthetic=True,metadataOnlyDistractors=30,warmupRound=-1,samples=samples),
                      output,indent=2)
