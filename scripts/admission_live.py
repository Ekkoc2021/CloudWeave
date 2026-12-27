"""Explicit opt-in. Synthetic telecom cases only, live chat and embedding charges."""
import sys
import uuid
from access_check import ADMIN, OTHER, TAG, MEMBERS, save, profile, scope, rotate, finish
from admission_check import LAUNCH, limit, routed, set_rules
from retrieval_check import plan, config, put
from workflow_check import app, request, call, node, publish, start, wait, ROOT, decision


def check():
    kb="fiber-"+TAG
    active="星桥演练规范 ZX15，以下只适用于测试线路。专线红灯先登记故障单，响应代号是 LX731。 工单升级组为 NOC462。"
    private="星桥专线红灯的响应代号是 HIDDEN992，仅供财务项目核对。"
    put(kb,"manual",active)
    put(kb,"restricted",private)
    plan(kb,config("HYBRID",minSimilarity=0.1))
    agent=app("dispatch",None,None,mode="RAG",knowledgeBase=kb,retrievalRef=kb+"@1",
        topK=2,timeoutSeconds=85,instructions="仅按本轮资料提取代号。用相同的英文字母和数字，保留引用编号。")
    workflow=publish("shift",[call("diagnose",agent,next="review"),
          node("review","APPROVAL",review="OWNER",effect={"kind":"EXPORT_REPORT"})],timeout=190)
    who="primary-"+TAG
    save(MEMBERS+"/"+who,profile(scope([agent],[kb+"/manual"],["export_report/"+workflow])))
    user=rotate(MEMBERS+"/"+who)
    set_rules(routes=[dict(channel="KEY",team="fiber",agent=agent)],teams={who:"fiber"},
              libraries={kb:limit(10,10000,2)})
    idem=uuid.uuid4().hex
    message="星桥演练规范 ZX15 专线红灯的响应代号是什么？只给代号和引用。"
    entry=routed(user,message,idem)
    hit=finish(user,entry)
    assert "LX731" in hit["answer"] and "[1]" in hit["answer"] and "HIDDEN992" not in hit["answer"]
    assert len(hit["citations"])==1
    url="/v1/sources/"+hit["citations"][0]["sourceId"]
    assert request(url,token=user)["documentKey"]=="manual"
    request(url,token=OTHER,status=404)
    assert routed(user,message,idem)["runId"]==hit["runId"]
    print("PASS live hybrid retrieval + chat, correct code and citation, scoped source, gateway replay")
    rid=start(workflow,"星桥演练规范 ZX15 的工单升级组是什么？只给组名代号和引用。",token=user)["id"]
    waiting=wait(rid,"APPROVAL",user,seconds=120)
    report=ROOT+rid+"/reports/review"
    request(report,token=user,status=404)
    decision(waiting["execution"],"APPROVE","已核对测试资料",ADMIN)
    result=wait(rid,token=user)
    doc=request(report,token=user)["body"]
    assert "NOC462" in doc and "[1]" in doc and "HIDDEN992" not in doc
    request(report,token=ADMIN,status=404)
    print("PASS live workflow + independent approval + restricted handover report, child calls",
          result["tasks"][0]["calls"],"child tokens",result["tasks"][0]["tokens"])
    request("/admin/knowledge-bases/"+kb+"/documents/manual?revision=1",method="DELETE",status=204)
    request(url,token=user,status=404)
    request(report,token=user,status=404)
    request(ROOT+rid,token=user,status=404)
    print("PASS source withdrawal closes source, parent and already approved report")


if __name__=="__main__":
    if sys.argv[1:]!=["--live"]:
        raise SystemExit("Use --live only in a disposable project with approved live credentials")
    original=request(LAUNCH)["config"]
    try:
        check()
    finally:
        set_rules(**original)
