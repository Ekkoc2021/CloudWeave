"""One row per offered operation, including errors and missed starts. Only local synthetic endpoints."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import threading
import time
import uuid

from launch_lab import PORTS, QUOTA, Path, change, guard, prepare, record, request_body, stats
from smoke import request, ADMIN, OTHER

clock = time.perf_counter
local = threading.local()
TIMINGS = ("submit", "firstAnswer", "stream", "read", "ms", "lag")


def send(slot, path, token, payload=None, stream=False):
    conn = local.clients[slot]
    headers = {"Authorization": "Bearer "+token, "Content-Type":"application/json"}
    if payload is not None:
        headers["Idempotency-Key"] = uuid.uuid4().hex
    conn.request("GET" if payload is None else "POST", path,
                 None if payload is None else json.dumps(payload).encode(), headers)
    res = conn.getresponse()
    if res.status not in (200, 202):
        code = json.loads(res.read()).get("code", "")
        raise Refusal(str(res.status)+"/"+(code if code in (
            "QPS_LIMIT", "RPM_LIMIT", "RATE_LIMITED", "CLUSTER_LIMIT") else "other"))
    if not stream:
        return json.loads(res.read())
    first, frames = None, []
    for line in res:
        if line.startswith(b"data: "):
            frame = json.loads(line[6:])
            if frame["type"] == "answer.delta" and first is None:
                first = clock()
            frames.append(frame)
    assert [x["seq"] for x in frames] == list(range(1, len(frames)+1))
    kinds = [x["type"] for x in frames]
    assert kinds[-1] == "run.completed" and kinds.count("run.completed") == 1 and first
    return first, kinds


class Refusal(Exception):
    pass


def sample(index, mode, keys, reuse, scheduled=None, proxy=False):
    start = clock()
    ms = lambda s: round(1000*s, 3)
    row = dict(mode=mode, replica=index%2, lag=ms(start-scheduled) if scheduled else 0)
    if scheduled and start-scheduled > .25:
        return dict(row, outcome="missed")
    targets = (18270,18270) if proxy else PORTS
    if getattr(local, "targets", None) != targets:
        for connection in getattr(local, "clients", []):
            connection.close()
        local.clients = [http.client.HTTPConnection("127.0.0.1", port, timeout=15) for port in targets]
        local.targets = targets
    slot = index%2
    try:
        if mode == "search":
            result = send(slot, "/v1/knowledge-bases/"+keys["kb"]+"/search", ADMIN,
                          dict(query="CWREF25", topK=3, retrievalRef=keys["ref"]))
            assert len(result["items"]) == 1
        else:
            token = OTHER if mode=="peer" else ADMIN
            run = send(slot, "/v1/agents/"+keys[mode]+"/runs",token,request_body(mode=="smart"))
            submitted = clock()
            if not reuse:
                local.clients[slot].close()
            path = "/v1/runs/"+run["runId"]
            first, frames = send(1-slot,path+"/events",token,stream=True)
            done = clock()
            if mode == "smart":
                assert frames.count("studio.tool")==2 and frames.count("studio.search")==1
                assert "studio.fallback" not in frames
            result = send(slot,path,token)
            assert result["status"]=="completed" and result["answer"]=="OK [1]"
            row.update(submit=ms(submitted-start),firstAnswer=ms(first-start),
                       stream=ms(done-submitted),read=ms(clock()-done))
        row["outcome"] = "ok"
    except Refusal as exc:
        row["outcome"] = str(exc)
    except (OSError, http.client.HTTPException, AssertionError, ValueError, KeyError) as exc:
        row["outcome"] = type(exc).__name__
    finally:
        if not reuse or row.get("outcome")!="ok":
            for c in local.clients:
                c.close()
    return dict(row, ms=ms(clock()-start))


def summary(rows, elapsed):
    ok=[row for row in rows if row["outcome"]=="ok"]
    return dict(count=len(rows), outcomes=dict(Counter(row["outcome"] for row in rows)),
                completedPerSecond=round(len(ok)/elapsed,2),
                times={k:stats([row[k] for row in ok if k in row]) for k in TIMINGS})


def measure(keys,mode,clients,n,rate=0,reuse=True,peerEvery=0):
    jobs=[]
    with ThreadPoolExecutor(clients) as pool:
        start=clock()
        for i in range(n):
            target=None
            if rate:
                target=start+i/rate
                time.sleep(max(0,target-clock()))
            jobs.append(pool.submit(sample,i,"peer" if peerEvery and i%peerEvery==0 else mode,
                                    keys,reuse,target))
        rows=[job.result() for job in jobs]
    elapsed=round(clock()-start,6)
    segments={key:summary([r for r in rows if r["mode"]==key], elapsed)
              for key in sorted({r["mode"] for r in rows})}
    print(mode,clients,rate,summary(rows,elapsed)["outcomes"],summary(rows,elapsed)["times"]["ms"],flush=True)
    return dict(mode=mode,clients=clients,offeredPerSec=rate,reuse=reuse,
                seconds=elapsed,rows=rows,byRoute=segments,summary=summary(rows,elapsed))

def exercise(keys, stage):
    previous=request(QUOTA)
    active=change(previous,qps=300,rpm=15000)
    report=dict(synthetic=True,stage=stage,runs=[],quotaRestored=False)
    try:
        runs=report["runs"]
        if stage==25:
            for mode in ("search","short","smart"):
                for clients in (1,4,8,12):
                    runs.append(measure(keys,mode,clients,24 if clients==1 else 48))
            for rate in (6,15,30):
                runs.append(measure(keys,"smart",24,rate*6,rate))
            runs.append(measure(keys,"smart",24,180,30,peerEvery=5))
            active=change(active,qps=1)
            time.sleep(1.2)
            race=measure(keys,"short",8,8)
            runs.append(race)
            assert race["summary"]["outcomes"]=={"ok":1,"429/QPS_LIMIT":7}
            time.sleep(1.2)
            assert sample(0,"short",keys,False)["outcome"]=="ok"
            report["recovered"]=True
        elif stage==26:
            for reuse in (True,False,False,True,False,True,True,False):
                runs.append(measure(keys,"smart",8,64,reuse=reuse))
        elif stage==30:
            runs.append(measure(keys,"search",8,48))
            runs.append(measure(keys,"short",8,48))
            runs.append(measure(keys,"smart",8,48))
            runs.append(measure(keys,"smart",24,90,15))
            runs.append(measure(keys,"smart",24,600,10))
        else:
            raise ValueError("unknown stage")
    finally:
        request(QUOTA,dict(expectedRevision=active["revision"],enabled=previous.get("enabled",True),
                           config=previous["config"]),"PUT")
        report["quotaRestored"]=request(QUOTA)["config"]==previous["config"]
        assert report["quotaRestored"]
    return report


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("stage",type=int,choices=[25,26,30])
    parser.add_argument("keys",type=Path,help="local file for disposable lab aliases")
    parser.add_argument("out",type=Path)
    args=parser.parse_args()
    guard()
    if args.out.exists():
        raise SystemExit("choose a new output")
    if not args.keys.exists():
        record(args.keys,prepare())
    record(args.out,exercise(json.loads(args.keys.read_text("utf8")),args.stage))
