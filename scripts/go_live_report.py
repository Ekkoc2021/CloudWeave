"""Offline cross-check of the launch lab. Never grants production approval."""
import json
from launch_report import ARCHIVE, check, report
from transport_compare import comparison


def read(name):
    return json.loads((ARCHIVE/(name+".json")).read_text("utf8"))


def prove_deployment(d):
    check(d["synthetic"] and d["internalNetwork"] and d["flyway"]==23,"environment")
    check(d["failedMigrations"]==d["pending"]==d["outstanding"]==0,"migration or backlog")
    expected=read("24-saturation")["driver"]["jarSha256"]
    check(len(d["replicas"])==2 and len({v["imageId"] for v in d["replicas"].values()})==1,
          "replica images")
    for r in d["replicas"].values():
        check(r["jar"]==expected and r["user"]=="65532:65532","build identity")
        check(r["dropAll"] and r["readOnly"] and r["noNewPrivileges"],"container permissions")
        check(r["liveness"]==r["readiness"]=="UP" and r["smoke"]["outcome"]=="ok","probe")
    check(d["managementStatus"]==404 and d["proxy"]["outcome"]=="ok","ingress")


def prove_business(d):
    check(d["synthetic"] and d["knowledge"]==dict(citations=1,emptyAbstained=True,emptyUsage=0,
                                                 crossTenant=404,revokedRead=401),"knowledge access")
    t=d["tickets"]
    check(t["missingGrant"]==[403]*4 and t["empty"]==t["extra"]==403,"joint ACL")
    check(t["tamper"]=="failed" and t["blockedToolCalls"]==0 and t["allowedToolCalls"]==1,"tool calls")
    check(d["feedback"]==dict(reviewers=3,questions=10,remaining=2,state="SUSPENDED"),"feedback")
    check(d["resilience"]["code"]=="TIMEOUT" and d["resilience"]["terminal"]=="run.failed","timeout")


def prove_recovery(d):
    r=d["rollout"]
    check(d["synthetic"] and 0<=r["bucket"]<r["percent"]==5 and r["state"]=="TRIPPED"
          and r["sequence"]==["failed","completed"],"rollout")
    s=d["service"]
    check(s["drain"]==[503,200,"DRAINING"] and s["restartToReadyMs"]>0 and
          len(s["whileStoppedMs"])==3 and min(s["whileStoppedMs"])>0 and s["afterMs"]>0,"draining")
    proof=d["backup"]
    check(set(proof["source"])=={"cw_run","cw_usage","cw_event","cw_resource_version","cw_skill_exam"}
          and proof["source"]==proof["restored"],"restore")
    return proof["source"]

def reconcile(before,ledger,runs):
    design=[("search",8,48,0),("short",8,48,0),("smart",8,48,0),
            ("smart",24,90,15),("smart",24,600,10)]
    check([(r["mode"],r["clients"],len(r["rows"]),r["offeredPerSec"]) for r in runs]==design,
          "acceptance workload")
    check(all(all(row["outcome"]=="ok" for row in arm["rows"]) for arm in runs),"acceptance failures")
    short,smart=48,48+90+600
    expected=dict(runs=short+smart,events=4*short+14*smart,charges=short+5*smart)
    actual={name:ledger[name]-before[table][0] for name,table in
            (("runs","cw_run"),("events","cw_event"),("charges","cw_usage"))}
    check(expected==actual,"ledger delta")
    check(ledger["unsettled"]==ledger["deadlocks"]==ledger["pending"]==ledger["badSequence"]==0,
          "ledger or sequence")
    check(ledger["failures"]==3,"fault injection count")
    return actual


if __name__=="__main__":
    report(25)
    check(comparison(report(26),read("26-counters"))==read("26-drill"),"paired comparison")
    prove_deployment(read("27-drill"))
    prove_business(read("28-drill"))
    before=prove_recovery(read("29-drill"))
    delta=reconcile(before,read("30-ledger"),report(30))
    print("PASS isolated lab, after restore check:",delta)
    print("Production approval pending external validation")
