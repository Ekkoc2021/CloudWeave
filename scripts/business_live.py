"""Explicit live embedding comparison and approved synthetic telecom dispatch to localhost only."""
from pathlib import Path
import json
import sys
import time
import urllib.request
from access_check import TAG, MEMBERS, profile, scope, save, rotate, finish
from memory_check import turn, template, settings, trace, forget
from workflow_check import app, request, call, node, publish, start, wait, decision, model
from retrieval_check import put

CASES = [
    ("专线光纤断裂维修 CWM101", "专线光纤怎么维修"),
    ("用户办理移动号码跨网迁移 CWM102", "换一家运营商如何保留原手机号"),
    ("国际漫游流量包 CWM103", "出国旅行上网怎么买套餐"),
    ("小区基站电源中断 CWM104", "附近信号塔突然停电"),
    ("社保缴费规则 CWM105", "如何养一盆薄荷"),
]


def compare(cases=CASES, output="semantic16.json", min_terms=None, strategies=None):
    backend = next(p for p in request("/admin/models/providers") if p["alias"]=="embed" and p["configured"])
    config = dict(name="历史向量对照",kind="EMBEDDING",provider="embed",model=backend["allowedModels"][0])
    vec="vec-"+TAG
    request("/admin/models/"+vec,dict(expectedRevision=0,enabled=True,config=config),"PUT")
    chat=model("ok")
    rows=[]
    for mode,threshold in strategies or [("KEYWORD",None),("HYBRID",0.65),("HYBRID",0.4)]:
        variant=mode.lower()+str(int((threshold or 0)*100))
        key="live-"+variant+"-"+TAG
        plan=dict(mode=mode,topK=1,tokens=128,minSimilarity=threshold,embeddingRef=vec+"@1" if mode=="HYBRID" else None)
        if min_terms is not None:
            plan.update(minTerms=min_terms)
        template(key,settings("WINDOW",archive=plan))
        agent=app("real-"+variant,chat,None,historyTurns=1,memoryRef=key+"@1",timeoutSeconds=75)
        for i,(past,query) in enumerate(cases):
            result=turn(agent,past)
            result=turn(agent,"客户积分兑换礼品 CWM888",result)
            result=turn(agent,"最近一轮用于占位",result)
            # Deterministic reader reports only labels in the history supplied to chat.
            result=turn(agent,"MEMORY_READ "+query,result)
            record=trace(result)
            negative=past.endswith("CWM105") or past.endswith("CWM999")
            expected="NONE" if negative else past[-6:]
            rows.append(dict(mode=mode,threshold=threshold,case=i+1,negative=negative,match=result["answer"]==expected,
                             assemblyMs=record["elapsedMs"],selected=record["retrieved"]))
            print(rows[-1])
            assert record["archiveMode"]==mode
            assert forget(result)["erased"]==4
    Path(output).write_text(json.dumps(rows,indent=2)+"\n",encoding="utf8")


def dispatch():
    kb="entry-"+TAG
    target="WO-LIVE-"+TAG.upper()
    put(kb,"manual","模拟专线演练 R16。红灯故障需要派至值守组 FZ623。仅适用于演练工单。")
    put(kb,"private","演练红灯故障应派给 HIDDEN999，仅限财务内部使用。")
    key="desk-"+TAG
    made=request("/admin/templates/apply",dict(preset="FIBER",target=key,name="专线派单",line="政企",knowledgeBase=kb))
    request("/admin/agents/"+key+"/publish",dict(revision=made["revision"]))
    graph=publish("dispatch",[call("diagnose",key,next="review"),
        node("review","APPROVAL",review="OWNER",effect=dict(kind="DISPATCH_TICKET",target=target,version=3))],timeout=150)
    member=MEMBERS+"/fiber-"+TAG
    rights=scope([key],[kb+"/manual"],["dispatch_ticket/"+target])
    save(member,profile(rights,delegable=True))
    caller=rotate(member)
    token=request("/v1/delegations",dict(rights=scope([key],[kb+"/manual"]),seconds=140,singleRun=True),token=caller)["token"]
    prompt="演练 R16 专线红灯故障应交给哪个值守组？请给出原始代号和引用序号。"
    from access_check import start as ask
    answer=finish(token,ask(token,key,prompt))
    assert "FZ623" in answer["answer"] and "HIDDEN999" not in answer["answer"] and len(answer["citations"])==1
    print("PASS live business preset, task credential and ACL-filtered RAG")
    fid=start(graph,prompt,token=caller)["id"]
    review=wait(fid,"APPROVAL",caller,seconds=105)
    assert "FZ623" in json.dumps(review) and "HIDDEN999" not in json.dumps(review)
    decision(review["execution"],"APPROVE","已核对演练组与指定工单")
    for state in ("APPLIED","COMPENSATED"):
        for _ in range(35):
            row=next(d for d in request("/admin/dispatches") if d["flow_id"]==fid)
            if row["state"]==state:
                break
            time.sleep(.25)
        assert row["state"]==state
        if state=="APPLIED":
            request("/admin/dispatches/"+row["id"]+"/compensate",
                    dict(version=row["version"],reason="演练结束"),status=204)
    with urllib.request.urlopen("http://127.0.0.1:18191/counts/"+row["id"],timeout=4) as r:
        assert json.load(r)==dict(write=1,undo=1,read=0)
    print("PASS live RAG plus independent approval, one simulated dispatch and one undo")


if __name__=="__main__":
    if sys.argv[1:] not in (["--live"],["--live","dispatch"],["--live","compare"]):
        raise SystemExit("Explicit --live required. Only run with the disposable lab and ticket fixture.")
    if "compare" not in sys.argv:
        dispatch()
    if "dispatch" not in sys.argv:
        compare()
