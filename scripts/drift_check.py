"""Member-driven review and withdrawal checks. Only synthetic test participants and messages."""
from concurrent.futures import ThreadPoolExecutor
from memory_check import settings, template, turn, trace, forget
from access_check import TAG, MEMBERS, scope, profile, save, rotate
from personal_check import model, app
from smoke import request


def scenario(advance=None):
    group = "review-"+TAG
    options = dict(capacity=8,topK=2,tokens=100,days=7,reviewDays=2,preferences=True)
    for invalid in (0, 7, 8):
        template(group,settings("WINDOW",personal=dict(options,reviewDays=invalid)),status=400)
    template(group,settings("WINDOW",personal=options))
    agent=app("review",model("ok"),None,memoryRef=group+"@1",historyTurns=2,timeoutSeconds=35)
    def grant(name):
        path=MEMBERS+"/"+name+"-"+TAG
        save(path,profile(scope([agent])))
        return rotate(path)
    alice,bob=grant("first"),grant("second")
    base="/v1/agents/"+agent+"/memories"
    text="值班格式 CWM141"
    first=turn(agent,text,token=alice)
    body=dict(question=text,sourceRun=first["runId"],expectedRevision=0,kind="PREFERENCE",confirm=True)
    active=request(base+"/handover",body,"PUT",token=alice)
    assert not active["reviewRequired"] and active["reviewAt"]<active["expiresAt"]
    old=turn(agent,"MEMORY_READ",token=alice)
    assert old["answer"]=="CWM141"
    child=turn(agent,"MEMORY_READ",old,token=alice)
    path=base+"/handover/review"
    pause=dict(id=active["id"],expectedRevision=1,decision="PAUSE")
    request(path,pause,status=403)
    request(path,pause,token=bob,status=404)
    if advance:
        advance(active["id"])
        pending=request(base,token=alice)["entries"][0]
        assert pending["revision"]==1
    else:
        pending=request(path,pause,token=alice)
        assert pending["revision"]==2
    assert pending["reviewRequired"]
    for previous in (old,child):
        trace(previous,token=alice,status=404)
        request("/v1/runs/"+previous["runId"]+"/events",token=alice,status=404)
    assert turn(agent,"MEMORY_READ",token=alice)["answer"]=="NONE"
    resume=dict(pause,expectedRevision=pending["revision"],decision="CONFIRM",question=text)
    request(path,dict(resume,question="不匹配"),token=alice,status=400)
    request(path,resume,token=bob,status=404)

    def attempt(_):
        try:
            return request(path,resume,token=alice)
        except AssertionError as error:
            assert error.args[0][1]==409,error
            return None
    with ThreadPoolExecutor(4) as pool:
        current,=filter(None,pool.map(attempt,range(4)))
    assert current["revision"]==pending["revision"]+1 and not current["reviewRequired"]
    assert current["expiresAt"]==active["expiresAt"]
    assert turn(agent,"MEMORY_READ",token=alice)["answer"]=="CWM141"
    for answer in (old,child):
        trace(answer,token=alice,status=404)
    assert forget(first,token=alice)["erased"]==1
    request(path,dict(pause,expectedRevision=current["revision"]),token=alice,status=404)
    assert not request(base,token=alice)["entries"]
    print("PASS", "scheduled" if advance else "manual", "review fence, ownership, four-way CAS, retention, no revival, source erasure")


if __name__=="__main__":
    scenario()
