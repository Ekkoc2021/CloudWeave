"""Planned isolation of A, stable-only service and restore into a NEW database. Synthetic lab only."""
import argparse
import json
import os
from pathlib import Path
import time
import uuid
import zlib

from access_check import ADMIN, finish
from capacity_lab import sample
from launch_lab import guard, record
from production_check import candidate, configure, submit
from rehearsal import DB, LABEL, ROOT, docker
from resilience_check import app, model
from smoke import TAG, request

GATEWAY="cw2530-nginx"
APP="cw2530-a"
FIXTURE=APP+"-fixture"
ADMIN_API="/admin/instance"


def rollout():
    # Choose an application for which the known lab member falls in the 5% bucket.
    for i in range(1000):
        name="check"+str(i)
        bucket=zlib.crc32(f"line-a\n{name}-{TAG}\nmaintainer".encode())%100
        if bucket<5:
            break
    else:
        raise RuntimeError("no matching cohort")
    key=app(name,model("ok"),None)
    candidate(key,model("always-down"))
    trial=configure(key,"START",percent=5,minimum=1,limit=50)["rollout"]
    t=time.monotonic()
    first=finish(ADMIN,submit(key,"candidate"),"failed")
    assert first["releaseId"]==trial["candidate"]
    second=finish(ADMIN,submit(key,"next"))
    assert second["releaseId"]==trial["stable"]
    state=request("/admin/rollouts/"+key)["rollout"]["status"]
    assert state=="TRIPPED"
    return dict(percent=5,bucket=bucket,minimum=1,errorThreshold=50,
                sequence=[first["status"],second["status"]],state=state,
                twoCallsMs=round(1000*(time.monotonic()-t)))


def route(run, single):
    conf=(ROOT/"deploy/production/rehearsal-nginx.conf").read_text("utf8")
    if single:
        assert conf.count("server cw2530-a:8186;")==1
        conf=conf.replace("server cw2530-a:8186;","server cw2530-a:8186 down;")
    run("exec","-i",GATEWAY,"sh","-ec",
        "cat > /tmp/next.conf && nginx -t -c /tmp/next.conf && "
        "cp /tmp/next.conf /tmp/cw.conf && nginx -s reload -c /tmp/cw.conf",
        data=conf.encode(),show=False)
    time.sleep(1)


def trip(keys):
    row=sample(0,"smart",keys,False,proxy=True)
    assert row["outcome"]=="ok",row["outcome"]
    return row["ms"]


def drain(value):
    current=request(ADMIN_API)
    request(ADMIN_API,dict(instance=current["instance"],draining=value),"PUT")


def failover(run,keys):
    result={}
    route(run,True)
    stop_started=False
    try:
        drain(True)
        request("/actuator/health/readiness",status=503)
        request("/actuator/health/liveness")
        assert submit(keys["short"],"draining",503)["code"]=="DRAINING"
        result["drain"]=[503,200,"DRAINING"]
        result["singleBeforeMs"]=trip(keys)
        idle=run("exec",DB,"psql","-XqAt","-U","cloudweave","-c",
                 "select count(*) from cw_run where status in ('queued','running')",show=False)
        if idle!="0":
            raise RuntimeError("active requests")
        stop_started=True
        run("stop","--timeout","45",APP,show=False)
        run("stop","--timeout","4",FIXTURE,show=False)
        assert run("inspect","-f","{{.State.Status}}",APP,show=False)=="exited"
        result["whileStoppedMs"]=[trip(keys) for _ in range(3)]
    finally:
        if stop_started:
            start=time.monotonic()
            run("start",APP,show=False)
            run("start",FIXTURE,show=False)
            for _ in range(60):
                try:
                    guard()
                    break
                except OSError:
                    time.sleep(1)
            else:
                raise RuntimeError("A not ready, keep B-only routing")
            result["restartToReadyMs"]=round(1000*(time.monotonic()-start))
        drain(False)
        guard()
        assert sample(0,"smart",keys,False)["outcome"]=="ok"
        route(run,False)
    result["afterMs"]=trip(keys)
    return result


def snapshot(run,db):
    tables=["cw_run","cw_event","cw_usage","cw_resource_version","cw_skill_exam"]
    sql=" union all ".join(
        f"select '{t}',count(*),sum(hashtextextended(to_jsonb(x)::text,0)) from {t} x"
        for t in tables)
    raw=run("exec",DB,"psql","-XqAt","-v","ON_ERROR_STOP=1","-U","cloudweave",
            "-d",db,"-c",sql,show=False)
    rows={name:[int(n),int(checksum)] for name,n,checksum in
          (line.split("|") for line in raw.splitlines())}
    assert set(rows)==set(tables)
    return rows

def restore(run):
    db="cw14_restore_"+uuid.uuid4().hex[:12]
    original=snapshot(run,"cloudweave")
    start=time.monotonic()
    run("exec","-i","-e","PGUSER=cloudweave","-e","SOURCE_DB=cloudweave",
        "-e","RESTORE_DB="+db,DB,"sh","-s",
        data=(ROOT/"deploy/production/restore-drill.sh").read_bytes().replace(b"\r\n",b"\n"),show=False)
    elapsed=round(1000*(time.monotonic()-start))
    copy=snapshot(run,db)
    assert original==copy
    return dict(dumpCreateRestoreMs=elapsed,source=original,restored=copy)


def execute(run,aliases,out):
    if not __debug__ or os.getenv("CW_SOAK")!="isolated" or Path(out).exists():
        raise SystemExit("requires a fresh isolated run with assertions")
    names=run("ps","--filter","label="+LABEL,"--format","{{.Names}}",show=False).splitlines()
    if not {APP,FIXTURE,DB,GATEWAY,"cw2530-b","cw2530-b-fixture"}<=set(names):
        raise SystemExit("missing dedicated lab members")
    guard()
    keys=json.loads(Path(aliases).read_text("utf8"))
    results=dict(synthetic=True,rollout=rollout())
    print("PASS 5% targeted candidate failed and stable release served the next run",flush=True)
    results["service"]=failover(run,keys)
    print("PASS drain, B served three complete runs, A restored",flush=True)
    results["backup"]=restore(run)
    record(out,results)
    print("PASS fresh database restored and five tables reconciled")


if __name__=="__main__":
    cli=argparse.ArgumentParser()
    cli.add_argument("aliases")
    cli.add_argument("output")
    args=cli.parse_args()
    execute(docker,args.aliases,args.output)
