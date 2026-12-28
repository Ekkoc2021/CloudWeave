"""Synthetic policy Q&A and a read-only ticket tool. No enterprise URLs or external models."""
import argparse
import json
from pathlib import Path
from urllib.request import urlopen
from time import perf_counter

from access_check import ADMIN, OTHER, TAG, MEMBERS, finish, profile, rotate, save, scope, start
from intelligence_check import GRANTS, INPUT, user
from launch_lab import guard, record
from quality_check import suspension
from resilience_check import app, model, policy, run
from retrieval_check import search
from smoke import request


def count():
    total=0
    for port in (18196,18197):
        with urlopen(f"http://127.0.0.1:{port}/count",timeout=3) as response:
            total+=json.load(response)
    return total


def knowledge(keys):
    kb=keys["kb"]
    ref=keys["ref"]
    rag=app("policy",model("ok"),None,mode="RAG",knowledgeBase=kb,retrievalRef=ref)
    member=MEMBERS+"/policy-"+TAG
    save(member,profile(scope([rag],[kb+"/policy"])))
    reader=rotate(member)
    hit=search(kb,ref,"CWREF25",token=reader)["items"]
    assert len(hit)==1 and hit[0]["documentKey"]=="policy"
    positive=finish(reader,start(reader,rag,"CWREF25"))
    assert positive["answer"]=="OK [1]" and len(positive["citations"])==1
    assert len(search(kb,ref,"NOTINPOLICY999",token=reader)["items"])==0
    abstain=finish(reader,start(reader,rag,"NOTINPOLICY999"))
    assert not abstain["citations"] and "无法确认" in abstain["answer"]
    assert not request("/v1/runs/"+abstain["runId"]+"/trace",token=reader)["usage"]
    search(kb,ref,"CWREF25",token=OTHER,status=404)
    request(member+"/revoke",dict(expectedVersion=2))
    request("/v1/runs/"+positive["runId"],token=reader,status=401)
    return dict(citations=len(positive["citations"]),emptyAbstained=True,emptyUsage=0,
                crossTenant=404,revokedRead=401)


def tickets(chat):
    key=app("ticket",chat,None,mode="AGENT",tools=["biz_joint"],
            requiredTools=["biz_joint"],inputNames=list(INPUT))
    before=count()
    denied=[]
    for i in range(len(GRANTS)):
        token=user("partial"+str(i),[key],GRANTS[:i]+GRANTS[i+1:])
        start(token,key,"S22",inputs=INPUT,status=403)
        denied.append(403)
    token=user("full",[key],GRANTS)
    start(token,key,"S22",inputs=dict(INPUT,filter='{"regions":[]}'),status=403)
    start(token,key,"S22",inputs=dict(INPUT,filter='{"regions":["west","other"]}'),status=403)
    finish(token,start(token,key,"S22 ALTER22",inputs=INPUT),"failed")
    blocked=count()-before
    assert blocked==0
    result=finish(token,start(token,key,"S22",inputs=INPUT))
    assert result["answer"]=="OK [1]"
    actual=count()-before
    assert actual==1
    return dict(missingGrant=denied,empty=403,extra=403,tamper="failed",
                blockedToolCalls=blocked,allowedToolCalls=actual)


def resilience():
    slow=app("limit",model("latency"),policy("business"),timeoutSeconds=5)
    begin=perf_counter()
    _,frames,_=run(slow,"deadline",expected="failed",code="TIMEOUT")
    assert not any(f["type"]=="studio.tool" for f in frames)
    return dict(elapsedMs=round((perf_counter()-begin)*1000),code="TIMEOUT",terminal=frames[-1]["type"])


if __name__=="__main__":
    cli=argparse.ArgumentParser()
    cli.add_argument("keys",type=Path)
    cli.add_argument("output",type=Path)
    args=cli.parse_args()
    guard()
    if args.output.exists():
        raise SystemExit("choose a new output")
    result={"synthetic":True}
    result["knowledge"]=knowledge(json.loads(args.keys.read_text("utf8")))
    chat=model("no-tool",tools=True)
    result["tickets"]=tickets(chat)
    result["resilience"]=resilience()
    suspension(chat)
    result["feedback"]=dict(reviewers=3,questions=10,remaining=2,state="SUSPENDED")
    record(args.output,result)
    print("PASS policy and ticket cases, failed tools, deadline and experience retirement")
