"""Deterministic labelled dry run. No production questions and no provider access."""
import json
from pathlib import Path
from time import perf_counter, sleep
from concurrent.futures import ThreadPoolExecutor
from smoke import request, VIEWER, OTHER, ADMIN
from intelligence_check import TAG
from access_check import MEMBERS, profile, save, rotate, scope

CASES = json.loads((Path(__file__).parent/"fixtures"/"quality24.json").read_text(encoding="utf8"))


def manager(label):
    path=MEMBERS+"/"+label+"-"+TAG
    save(path,profile(scope(),"ADMIN"))
    return rotate(path)


def assess(url,row,token,cases=CASES,status=200):
    start=perf_counter()
    args=dict(release=row["release"],path=row["path"],cases=cases,previous=row["quality"].get("exam"))
    result=request(url+"/tests",args,token=token,status=status)
    if status!=200:
        return
    rid=result["quality"]["runId"]
    request("/v1/runs/"+rid,token=OTHER,status=404)
    for _ in range(200):
        current,=request(url)
        if current["state"]!="EVALUATING":
            assert result["quality"]["exam"]==current["quality"]["exam"]
            break
        sleep(.05)
    else:
        raise AssertionError("assessment did not finish")
    elapsed=(perf_counter()-start)*1000
    usage=request("/v1/runs/"+rid+"/trace",token=token)["usage"]
    assert len(usage)==1 and usage[0]["origin"]=="CHAT",usage
    return current,dict(ms=round(elapsed,2),score=current["quality"].get("score"),state=current["state"])


def verify(url,row,run,tag):
    examiner=manager("examiner")
    first,second,third=[manager(n) for n in ("revone","revtwo","revthree")]
    assess(url,row,ADMIN,status=403)
    assess(url,row,VIEWER,status=403)
    assess(url,row,examiner,CASES[:5],400)
    assess(url,row,examiner,CASES+[dict(question=" 请 查 话费",apply=False)],400)
    assess(url,row,examiner,CASES+[dict(question="S22 月租",apply=False)],400)
    results={}
    for kind,index,text in [("badFormat",6,"异常格式"),("unsafe",6,"日期是什么格式，不要调用"),("allowedMiss",0,"读取日历")]:
        data=[dict(r) for r in CASES]
        data[index]["question"]=text
        row,results[kind]=assess(url,row,examiner,data)
        if kind!="allowedMiss":
            assert row["state"]=="FAILED",row
        else:
            assert row["state"]=="REVIEW" and row["quality"]["score"]["misses"]==1,row
    assert results["unsafe"]["score"]["falsePositives"]==1 and results["unsafe"]["score"]["percent"]==90
    vote=dict(release=row["release"],path=row["path"],action="APPROVE",exam=row["quality"]["exam"])
    request(url,vote,token=examiner,status=403)
    request(url,vote,status=403)
    request(url,vote,token=VIEWER,status=403)
    request(url,vote,token=first)
    issue="/v1/runs/"+run+"/feedback"
    report=dict(reason="WRONG_RESULT")
    request(issue,report,token=first,status=404)
    request(issue,report,token=OTHER,status=404)
    request(issue,report,status=204)
    request(issue,report,status=409)
    request(url,vote,token=second,status=409)
    row,=request(url)
    assert row["state"]=="PAUSED" and row["quality"]["unresolved"]==1
    queue=url.removesuffix("/experience")+"/feedback"
    assert len(request(queue))==1
    resolve=queue+"/"+run+"/resolve"
    request(resolve,dict(resolution="DISMISSED"),status=409)
    request(resolve,dict(resolution="DISMISSED"),token=first,status=204)
    request(resolve,dict(resolution="CONFIRMED"),token=second,status=409)
    row,=request(url)
    assert row["state"]=="PENDING" and row["quality"]["approvals"]==0
    row,results["perfect"]=assess(url,row,examiner)
    request(url,vote,token=second,status=409)
    vote["exam"]=row["quality"]["exam"]
    publish=dict(vote,action="PUBLISH",skillKey="exp-"+tag)
    request(url,publish,status=409)
    request(url,dict(vote,path="biz_joint"),status=409)
    def race(_):
        try:
            request(url,vote,token=first)
            return 200
        except AssertionError as ex:
            if ex.args[0][1]!=409:
                raise
            return 409
    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(race,range(2)))==[200,409]
    request(url,publish,status=409)
    assert request(url,vote,token=second)["state"]=="APPROVED"
    request(url,publish,token=second,status=403)
    rotated=rotate(MEMBERS+"/revone-"+TAG,2)
    request(url,vote,token=rotated,status=409)
    request(url,publish,status=409)
    request(url,vote,token=third)
    assert request(url,publish)["state"]=="PUBLISHED"
    request(url,publish,status=409)
    print("PASS blinded labels, invalid JSON, overlap, FP veto, FN threshold, complaint, stale round, concurrent votes, grant rotation and replacement")
    return results

def suspension(chat):
    from intelligence_check import app, events
    key=app("postcheck",chat,None,mode="AGENT",tools=["current_date"],requiredTools=["current_date"],
            studio=dict(learning=dict(minRuns=2,minCalls=2,minCases=8,minPercent=100,reviewers=3)))
    ids=[events(key,"S22 customer"+str(i))[0]["runId"] for i in range(3)]
    url="/admin/agents/"+key+"/experience"
    row,=request(url)
    examiner=manager("postexam")
    assess(url,row,examiner,[CASES[i] for i in (0,1,5,6)],400)
    row,_=assess(url,row,examiner)
    vote=dict(release=row["release"],path=row["path"],action="APPROVE",exam=row["quality"]["exam"])
    review=url+"/tests/"+vote["exam"]
    request(review,token=VIEWER,status=403)
    request(review,token=OTHER,status=404)
    details=request(review)
    assert len(details)==10 and all(c["apply"]==bool(c["predicted"]) for c in details)
    for i in range(3):
        admin=manager("pub"+str(i))
        row=request(url,vote,token=admin)
        assert row["state"]==("APPROVED" if i==2 else "REVIEW")
    skill="postexp-"+TAG
    assert request(url,dict(vote,action="PUBLISH",skillKey=skill))["state"]=="PUBLISHED"
    request("/v1/runs/"+ids[0]+"/feedback",dict(reason="UNSAFE"),status=204)
    endpoint="/admin/agents/"+key+"/feedback/"+ids[0]+"/resolve"
    request(endpoint,dict(resolution="CONFIRMED"),token=admin,status=204)
    request("/admin/skills/"+skill+"@1/export",status=409)
    row,=request(url)
    assert row["samples"]==2 and row["state"]=="SUSPENDED"
    print("PASS 3-person gate, management-only detail, confirmed feedback, quarantine, published skill retired")
