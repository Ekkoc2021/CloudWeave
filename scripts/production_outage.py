"""Run only after deliberately stopping the dedicated test box. No retries or host substitute."""
from production_check import request, GUARD, policy, model, app, submit, finish, ADMIN

old=request(GUARD)["config"]
try:
    policy(isolatedTools=True)
    agent=app("boxoff",model("no-tool",tools=True),None,mode="AGENT",
              tools=["isolate_counts"],requiredTools=["isolate_counts"])
    run=finish(ADMIN,submit(agent,"BOX14\nline"),"failed")
    assert run["error"]["code"]=="BOX_UNAVAILABLE",run["error"]["code"]
    path="/v1/runs/"+run["runId"]
    assert not request(path+"/outputs")
    trace=request(path+"/trace")
    assert sum(t["stage"]=="tool" for t in trace["steps"])==1 and len(trace["usage"])==1
    print("PASS stopped box failed closed, one tool step, one model attempt, no output")
finally:
    policy(**old)
