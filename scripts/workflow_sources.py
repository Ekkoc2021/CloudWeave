"""A withdrawn citation must also fence outputs derived by later workflow nodes."""
import time
from workflow_check import (app, call, model, node, request, start, wait, publish, TAG, ROOT,
                            REVIEW, manager, decision)
from retrieval_check import config, plan, put


def main():
    kb = "source-"+TAG
    vector = model("index-only")
    put(kb, "alpha", "INDEX_MARK alpha", vector)
    plan(kb, config("KEYWORD"))
    chat = model("ok")
    evidence = app("proof",chat,None,mode="COMPOSED",knowledgeBase=kb,topK=1,
                   retrievalRef=kb+"@1",timeoutSeconds=35)
    writer = app("response",chat,None)
    flow = publish("lineage",[call("proof",evidence,next="writer"),
                              call("writer",writer,next="review"),
                              node("review","APPROVAL",review="ADMIN")])
    rid = start(flow,"alpha")["id"]
    pending = wait(rid,"APPROVAL")
    reviewer = manager()
    assert any(i["execution"]["id"]==rid for i in request(REVIEW,token=reviewer))
    children = {t["node"]:t["runId"] for t in pending["tasks"]}
    child = "/v1/runs/"+children["writer"]
    assert request("/v1/runs/"+children["proof"])["citations"]
    assert not request(child)["citations"]
    request("/admin/knowledge-bases/"+kb+"/documents/alpha?revision=1",method="DELETE",status=204)
    request(ROOT+rid,status=404)
    request(child,status=404)
    request(child+"/events",status=404)
    assert all(i["execution"]["id"]!=rid for i in request(REVIEW,token=reviewer))
    # A stale action is rejected either by the visibility fence or by terminal epoch change.
    time.sleep(1.5)
    decision(pending["execution"],"APPROVE",token=reviewer,status=409)
    print("PASS cited source withdrawal blocks approval, parent, derived no-citation child and SSE")


if __name__=="__main__":
    main()
