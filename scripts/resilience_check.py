"""Isolated lab only. Run the model fixture and inject deploy/test-resilience.json first."""
from smoke import request, TAG, OTHER, VIEWER
import time
import uuid


def model(name, stream=False, tools=False):
    key = name + "-" + TAG + ("-s" if stream else "")
    vector = name == "index-only"
    config = dict(name=name, provider="lab-vector" if vector else "lab", model=name,
                  kind="EMBEDDING" if vector else "CHAT", tools=tools, streaming=stream)
    if not vector:
        config["maxTokens"] = 256
    request("/admin/models/"+key,dict(expectedRevision=0,enabled=True,config=config),"PUT")
    return key+"@1"


def policy(name, fallbacks=(), **changes):
    key = name+"-"+TAG
    config = dict(name=name,attempts=1,backoffMs=50,maxWaitMs=200,threshold=0,cooldownSeconds=3,
                  retryOn=["SERVER","CONNECTION","TIMEOUT","EMPTY","RATE_LIMIT"],
                  fallbacks=list(fallbacks),keywordFallback=False)
    config.update(changes)
    request("/admin/policies/"+key,dict(expectedRevision=0,enabled=True,config=config),"PUT")
    return key+"@1"


def app(name,primary,policy_ref,expected=200,**changes):
    key = name+"-"+TAG
    config = dict(name=name,mode="CHAT",instructions="Answer concisely",description="synthetic test",
                  modelRef=primary,policyRef=policy_ref,historyTurns=0,topK=3,timeoutSeconds=15)
    config.update(changes)
    request("/admin/agents/"+key,dict(expectedRevision=0,spec=config),"PUT")
    request("/admin/agents/"+key+"/publish",dict(revision=1),status=expected)
    return key


def begin(key,message):
    return request("/v1/agents/"+key+"/runs",dict(message=message),status=202,
                   **{"Idempotency-Key":uuid.uuid4().hex})["runId"]


def run(key,message="run",expected="completed",code=None):
    rid=begin(key,message)
    path="/v1/runs/"+rid
    frames=request(path+"/events")
    result=request(path)
    outcomes=[e["outcome"] for e in request("/admin/policies/attempts?runId="+rid)][::-1]
    assert result["status"]==expected,(key,result.get("error"),outcomes)
    if code:
        assert result["error"]["code"]==code,(key,result.get("error"),outcomes)
    assert frames[-1]["type"]=="run."+expected
    assert len([f for f in frames if f["type"] in ("run.completed","run.cancelled","run.failed")])==1
    return outcomes,frames,rid


def main():
    request("/admin/policies",token=VIEWER,status=403)
    backup=model("ok")
    primary=model("always-down")
    normal=policy("normal",[backup],attempts=2)
    app("duplicate",backup,normal,expected=400)
    app("wrongtool",primary,normal,expected=400,mode="AGENT",tools=["current_date"])
    app("missing",primary,"absent@1",expected=404)
    print("PASS scope, duplicate target, capability and reference checks",flush=True)
    key=app("recover",primary,normal)
    outcomes,_,rid=run(key)
    assert outcomes==["MODEL_SERVER","MODEL_SERVER","OK"],outcomes
    assert not request("/admin/policies/attempts?runId="+rid,token=OTHER)
    streamed=app("prestream",model("always-down",stream=True),normal)
    assert run(streamed)[0]==["MODEL_SERVER","MODEL_SERVER","OK"]
    print("PASS failure before first streaming batch allows failover",flush=True)
    assert run(app("once",model("once"),normal),TAG)[0]==["MODEL_SERVER","OK"]
    assert run(app("auth",model("auth"),normal),expected="failed",code="MODEL_AUTH")[0]==["MODEL_AUTH"]
    assert run(app("quota",model("quota"),normal))[0]==["MODEL_RATE_LIMIT","OK"]
    assert run(app("empty",model("blank"),normal))[0]==["EMPTY_RESPONSE","EMPTY_RESPONSE","OK"]
    print("PASS retry, failover, 401 stop, 429 Retry-After budget, empty answer",flush=True)
    switch=policy("breaker",[backup],threshold=1,cooldownSeconds=2)
    circuit=app("halfopen",model("transient"),switch)
    assert run(circuit,"FAIL")[0]==["MODEL_SERVER","OK"]
    assert run(circuit)[0]==["CIRCUIT_OPEN","OK"]
    time.sleep(2.1)
    assert run(circuit)[0]==["OK"]
    print("PASS breaker open, skip, half-open recovery",flush=True)
    index=model("index-only")
    kb="lab-"+TAG
    request("/admin/knowledge-bases/"+kb+"/documents/manual",dict(
          title="青禾",text="INDEX_MARK 青禾宽带手册",embeddingRef=index),"PUT")
    on=policy("keyword",keywordFallback=True)
    off=policy("blocked")
    opts={"mode":"RAG","knowledgeBase":kb}
    assert run(app("lexical",backup,on,**opts),"青禾")[0]==["KEYWORD_ONLY","OK"]
    assert run(app("denied",backup,off,**opts),"青禾",expected="failed",code="EMBEDDING_FAILED")[0]==[]
    print("PASS optional keyword-only fallback, strict failure mode",flush=True)
    guard=app("required",model("no-tool",tools=True),off,mode="COMPOSED",
              tools=["current_date"],requiredTools=["current_date"])
    _,frames,_=run(guard,expected="failed",code="TOOL_REQUIRED")
    assert not any(f["type"]=="answer.delta" for f in frames)
    post=app("after-tool","no-tool-"+TAG+"@1",policy("safe",attempts=3),mode="COMPOSED",
             tools=["current_date"],requiredTools=["current_date"])
    assert run(post,"POST_TOOL",expected="failed",code="MODEL_SERVER")[0]==["OK","MODEL_SERVER"]
    print("PASS no replay after a successful tool operation",flush=True)
    stream=app("partial",model("broken-stream",True),normal)
    outcomes,frames,_=run(stream,expected="failed")
    assert len(outcomes)==1 and any(f["type"]=="answer.delta" for f in frames),outcomes
    print("PASS missing required tool blocked and no retry after delta",flush=True)
    slow = app("slow",model("latency"),normal,timeoutSeconds=5)
    rid=begin(slow,"cancel")
    time.sleep(1.2)
    assert request("/v1/runs/"+rid+"/cancel",method="POST")["status"]=="cancelled"
    _,_,expired=run(slow,"deadline",expected="failed",code="TIMEOUT")
    time.sleep(.8)
    for task in (rid,expired):
        events=request("/admin/policies/attempts?runId="+task)
        assert [event["outcome"] for event in events]==["ABORTED"],events
    assert request("/v1/runs/"+rid)["status"]=="cancelled"
    print("PASS cancellation and deadline terminal states",flush=True)


if __name__=="__main__":
    main()
