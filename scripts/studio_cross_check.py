"""Extra checks for structured RAG and model recovery on the isolated studio lab."""
from studio_check import BASE, ADMIN, TAG, OUTPUT, turn, app, model, request, version, skill
from retrieval_check import config, plan, put
from resilience_check import policy


def check():
    kb = "cross-"+TAG
    put(kb,"west","INDEX_MARK X7 国际语音资费每分钟两元。",model("index-only"))
    evidence = dict(exactIdentifiers=True, minCoverage=0, topics=[["语音"],["资费"]], requireTopic=True)
    plan(kb,config("HYBRID",evidence=evidence))
    chat = model("ok")
    key = app("bound",chat,None,mode="RAG",instructions="STUDIO21",knowledgeBase=kb,
              retrievalRef=kb+"@1",studio=dict(output=OUTPUT))
    _,good = turn(key,{},"INDEX_MARK X7 国际语音资费")
    assert len(good["citations"])==1
    _,bad = turn(key,{},"INDEX_MARK X77 国际语音资费",expected="failed")
    assert bad["error"]["code"]=="NO_EVIDENCE" and not bad.get("answer")
    print("PASS structured RAG citation recheck and NO_EVIDENCE with zero answer deltas")
    retry = policy("recover",[chat],attempts=1)
    key = app("recovery",model("always-down"),retry,studio=dict(output=OUTPUT))
    _,ok = turn(key,{},"STUDIO21")
    attempts = request("/admin/policies/attempts?runId="+ok["runId"])
    assert len(attempts)==2
    print("PASS primary failure, fallback, output validation and single answer delta")
    name = "budget-"+TAG
    version(name,skill([],instructions="long content for budget test"))
    req = dict(name="budget",mode="CHAT",instructions="STUDIO21",description="lab",modelRef=chat,
               historyTurns=0,topK=3,timeoutSeconds=15,studio=dict(skills=[dict(ref=name+"@1")],perSkillTokens=1))
    problem=request("/admin/agents/guarded-"+TAG+"/preflight",dict(spec=req,sample=dict(message="hello")),status=422)
    assert problem["code"]=="SKILL_CONTENT_LIMIT"
    print("PASS preflight blocks selected skills above the version cap")


if __name__=="__main__":
    if BASE!="http://127.0.0.1:8186":
        raise SystemExit("Requires disposable loopback lab")
    check()
