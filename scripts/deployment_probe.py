"""Inspect only the dedicated rehearsal. Never serialize environment, arguments, or trace payloads."""
import argparse
import json
from pathlib import Path
from urllib.request import urlopen

from rehearsal import docker, DB, NETWORK
from launch_lab import PORTS, digest, guard, record
from capacity_lab import sample


def containers(run):
    data={}
    assert run("network","inspect","-f","{{.Internal}}",NETWORK,show=False)=="true"
    for suffix in ("a","b"):
        name="cw2530-"+suffix
        fmt="{{.Config.User}} {{.HostConfig.ReadonlyRootfs}} {{.HostConfig.NanoCpus}} "+\
            "{{.HostConfig.Memory}} {{.RestartCount}} {{.State.Running}} "+\
            "{{json .HostConfig.CapDrop}} {{json .HostConfig.SecurityOpt}} {{.Image}}"
        user,ro,cpu,mem,restarts,running,cap,policy,image=run(
            "inspect","-f",fmt,name,show=False).split()
        assert user=="65532:65532" and ro==running=="true"
        assert "ALL" in json.loads(cap) and "no-new-privileges" in json.loads(policy)
        jar=run("exec",name,"sha256sum","/opt/cloudweave/app.jar",show=False).split()[0]
        data[suffix]=dict(user=user,readOnly=True,dropAll=True,noNewPrivileges=True,
                          nanoCpus=int(cpu),memoryBytes=int(mem),restarts=int(restarts),
                          imageId=image,jar=jar)
    assert data["a"]["imageId"]==data["b"]["imageId"]
    query="""select max(version::int), count(*) filter(where not success),
            (select count(*) from cw_usage where basis='RESERVED'),
            (select count(*) from cw_run where status in ('queued','running'))
            from flyway_schema_history"""
    version,failed,pending,queue=map(int,run("exec",DB,"psql","-XqAt","-v","ON_ERROR_STOP=1",
        "-U","cloudweave","-c",query,show=False).split("|"))
    assert (version,failed,pending,queue)==(23,0,0,0)
    return dict(synthetic=True,internalNetwork=True,replicas=data,flyway=version,
                failedMigrations=failed,pending=pending,outstanding=queue)


def verify(snapshot,keys,jar):
    guard()
    probe=json.loads(Path(snapshot).read_text("utf8"))
    expected=digest(jar)
    for i,key in enumerate(("a","b")):
        replica=probe["replicas"][key]
        assert replica["jar"]==expected
        for path in ("readiness","liveness"):
            with urlopen(f"http://127.0.0.1:{PORTS[i]}/actuator/health/{path}",timeout=4) as r:
                replica[path]=json.load(r)["status"]
                assert replica[path]=="UP"
        replica["smoke"]=sample(i,"smart",keys,False)
        assert replica["smoke"]["outcome"]=="ok"
    # Exercise all three legs through the internal proxy as well as direct probes.
    import http.client
    client=http.client.HTTPConnection("127.0.0.1",18270,timeout=15)
    try:
        client.request("GET","/admin/instance")
        with client.getresponse() as response:
            response.read()
            assert response.status==404
        probe["managementStatus"]=404
    finally:
        client.close()
    probe["proxy"]=sample(0,"smart",keys,False,proxy=True)
    assert probe["proxy"]["outcome"]=="ok"
    return probe


if __name__=="__main__":
    cli=argparse.ArgumentParser()
    cli.add_argument("snapshot")
    cli.add_argument("--keys",type=Path)
    cli.add_argument("--jar")
    cli.add_argument("--out")
    args=cli.parse_args()
    if not __debug__:
        raise SystemExit("assertions required")
    if args.out:
        record(args.out,verify(args.snapshot,json.loads(args.keys.read_text("utf8")),args.jar))
    else:
        record(args.snapshot,containers(docker))
