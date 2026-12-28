"""Package one run after sampling stops. A partial run can never be promoted by this script."""
import argparse
import json
from pathlib import Path

from billing_observations import aggregate
from intelligence_report import verify_samples
from phase24_report import sustained, tail, incident, measure_windows
from tail_probe import align


def read(path):
    return json.loads(path.read_text("utf-8-sig"))


def pack(args):
    driver=read(args.driver)
    windows=driver["windows"]
    if args.failures:
        if args.interrupted or not args.jar:
            raise ValueError("incident requires a completed driver and the launch artifact")
        summary=measure_windows(driver)
    else:
        summary=verify_samples(driver,complete=not args.interrupted)
    if args.interrupted and len(windows)>=60:
        raise ValueError("expected an incomplete driver file")
    resources=[json.loads(line) for line in args.resources.read_text("utf-8-sig").splitlines() if line.strip()]
    observed=aggregate(args.activity,args.start,len(windows))
    data=dict(partial=args.interrupted,driver=driver,resources=resources,waits=observed,
              probe=align(driver,args.heartbeat,args.logs))
    if args.interrupted:
        data.update(synthetic=True,computed=dict(summary=summary,**tail(driver)),
                    note="Interrupted. Only closed client windows. No quota restoration or end-of-run checks assumed.")
    else:
        if not all((args.database,args.meter,args.gaps)):
            raise ValueError("missing SQL evidence")
        if not args.minutes:
            raise ValueError("missing minute evidence")
        data.update(database=read(args.database),meter=read(args.meter),gaps=read(args.gaps),
                    internal=read(args.minutes))
        if args.failures:
            from hashlib import sha256
            # Failed driver exits before attaching metadata. Preserve it verbatim.
            data.update(synthetic=True,gate="FAILED",failures=read(args.failures),
                        artifactSha256=sha256(args.jar.read_bytes()).hexdigest())
            data["computed"]=incident(data)
        else:
            data["computed"]=sustained(data)
    return data


if __name__=="__main__":
    cli=argparse.ArgumentParser()
    for name in ("driver","resources","activity","heartbeat"):
        cli.add_argument("--"+name,required=True,type=Path)
    cli.add_argument("--logs",required=True,type=Path,nargs=2,help="safepoint logs in UTC")
    cli.add_argument("--start",required=True,type=float,help="epoch of first cw_run.created_at in the dedicated database")
    for name in ("database","meter","gaps","minutes","failures","jar"):
        cli.add_argument("--"+name,type=Path)
    cli.add_argument("--interrupted",action="store_true")
    cli.add_argument("--out",type=Path,required=True)
    args=cli.parse_args()
    result=pack(args)
    with args.out.open("x",encoding="utf8",newline="\n") as out:
        out.write(json.dumps(result,ensure_ascii=False,separators=(",",":"))+"\n")
    print(result["computed"]["summary"],tail(result["driver"]))
