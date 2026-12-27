"""Verify admission across a rolling deployment. Isolated replicas only. See the runbook."""
import os
import sys
import urllib.request
import uuid
from pathlib import Path
from smoke import ADMIN, BASE, request
from resilience_check import model, app
from admission_soak import send, ORIGINS, GATE
from admission_check import LAUNCH, set_rules, routed
from access_check import finish


def main():
    if BASE!=ORIGINS[0] or os.environ.get("CW_SOAK")!="isolated":
        raise SystemExit("Disposable Docker environment required")
    import smoke
    new="http://127.0.0.1:18188"
    with urllib.request.urlopen(new+"/production.js",timeout=5) as res:
        assert res.read()==(Path(__file__).resolve().parents[1]/"web"/"production.js").read_bytes()
    with urllib.request.urlopen(new+"/actuator/health/readiness",timeout=5) as res:
        assert res.status==200
    original=request(LAUNCH)["config"]
    instance=request("/admin/instance")["instance"]
    key=app("rolling",model("ok"),None)
    idem=uuid.uuid4().hex
    try:
        set_rules(routes=[dict(channel="BOOTSTRAP",agent=key)])
        first=routed(text="cutover",idem=idem)
        request("/admin/instance",dict(instance=instance,draining=True),"PUT")
        request("/actuator/health/readiness",status=503)
        request("/actuator/health/liveness")
        routed(code=503)
        assert send(1,GATE,dict(message="cutover"),idem)["runId"]==first["runId"]
        smoke.BASE=new
        assert routed(text="cutover",idem=idem)["runId"]==first["runId"]
        result=finish(ADMIN,first)
        trace=request("/v1/runs/"+result["runId"]+"/trace")
        assert len(trace["usage"])==1
        second=finish(ADMIN,routed(text="next"))
        assert second["runId"]!=first["runId"] and second["answer"]=="OK [1]"
        print("PASS three versions of the same request, one run, one charge, readiness split, new traffic, exact packaged JavaScript")
    finally:
        smoke.BASE=BASE
        if "--keep-drained" not in sys.argv:
            request("/admin/instance",dict(instance=instance,draining=False),"PUT")
        set_rules(**original)


if __name__=="__main__":
    main()
