"""Fixed closed-loop workload on two isolated replicas, never on a user-provided origin."""
import json
import http.client
import io
import threading
import math
import os
import sys
import time
import uuid
from urllib.error import HTTPError
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import admission_soak as soak
from resilience_check import app, model
from smoke import BASE, ADMIN

PORTS = {"local": (8186, 8187), "smart": (8196, 8197)}.get(os.getenv("CW_LOAD_PAIR"), (18187, 18188))
ORIGINS = tuple("http://127.0.0.1:"+str(port) for port in PORTS)


local = threading.local()
LIMIT_CODES = {"QPS_LIMIT", "RPM_LIMIT", "CLUSTER_LIMIT", "RATE_LIMITED"}


def rejection_reason(error):
    """Only persist known admission codes. Never emit response text, tokens or trace IDs."""
    try:
        with error:
            body = json.loads(error.read(4096))
        if isinstance(body, dict) and body.get("code") in LIMIT_CODES:
            return body["code"]
    except (OSError, TypeError, ValueError, http.client.HTTPException, RecursionError):
        pass
    return "OTHER"


def send(origin, path, payload=None, idem=None):
    if not local.reuse:
        return soak.send(origin, path, payload, idem)
    if not hasattr(local, "pool"):
        local.pool = [http.client.HTTPConnection("127.0.0.1", port,timeout=30) for port in PORTS]
    conn = local.pool[origin]
    headers = {"Authorization":"Bearer "+ADMIN, "Content-Type":"application/json"}
    if idem:
        headers["Idempotency-Key"]=idem
    conn.request("GET" if payload is None else "POST",path,
                 None if payload is None else json.dumps(payload).encode(),headers)
    res = conn.getresponse()
    body = res.read()
    if res.status not in (200,202):
        raise HTTPError(path,res.status,"HTTP failure",{},io.BytesIO(body))
    if path.endswith("/events"):
        return [json.loads(line[6:])["type"] for line in body.splitlines() if line.startswith(b"data: ")]
    return json.loads(body)


def sample(i, path, agent, reuse, slots, payload=None):
    local.reuse = reuse
    origin = i % 2
    idem = uuid.uuid4().hex
    start = time.perf_counter()
    if slots:
        slots.acquire()
    try:
        body = payload(idem) if payload else dict(message="合成验收 测试专线 "+idem[:8])
        run = send(origin, path, body, idem)
        submitted = time.perf_counter()
        assert run["agentKey"] == agent
        location = "/v1/runs/"+run["runId"]
        events = send(1-origin, location+"/events")
        delivered = time.perf_counter()
        assert events[-1] == "run.completed" and events.count("run.completed") == 1
        if payload:
            assert events.count("studio.tool") == 2 and events.count("studio.search") == 1
            assert "studio.fallback" not in events and events.count("studio.prepare") == 1
        result = send(origin, location)
        assert result["status"] == "completed" and result["answer"] == "OK [1]"
        done = time.perf_counter()
        return [origin, "ok", *[round(ms*1000, 2) for ms in (
            done-start, submitted-start, delivered-submitted, done-delivered)]]
    except Exception as error:
        row = [origin, type(error).__name__+str(getattr(error, "code", "")),
               round((time.perf_counter()-start)*1000, 2)]
        if isinstance(error, HTTPError) and error.code == 429:
            row.extend([None, None, None, rejection_reason(error)])
        return row
    finally:
        if slots:
            slots.release()


def main(target, levels):
    if BASE != ORIGINS[0] or os.environ.get("CW_SOAK") != "isolated":
        raise SystemExit("Use an isolated project with disposable data")
    soak.ORIGINS = ORIGINS
    key = app("perf", model("ok"), None, timeoutSeconds=25)
    path = "/v1/agents/"+key+"/runs"
    data = dict(series=["replica", "outcome", "ms", "submit", "stream", "read", "limitIfRejected"], levels=[])
    for level in levels:
        reuse = level.startswith(("k","b"))
        slots = threading.BoundedSemaphore(12) if level.startswith("b") else None
        clients, count = map(int, level.lstrip("kb").split("x"))
        assert 1 <= clients <= 32 and 1 <= count <= 512
        with ThreadPoolExecutor(clients) as pool:
            start = time.perf_counter()
            rows = list(pool.map(lambda i: sample(i, path, key, reuse, slots),range(count)))
            seconds = time.perf_counter()-start
        ok = [r for r in rows if r[1]=="ok"]
        p95 = [sorted(r[i] for r in ok)[math.ceil(len(ok)*.95)-1] for i in range(2,6)] if ok else []
        result = dict(bounded=bool(slots),reuse=reuse,clients=clients,seconds=round(seconds,4),ok=len(ok),
                      rps=round(len(ok)/seconds,2),p95=p95,samples=rows)
        data["levels"].append(result)
        print(level, len(ok), result["rps"], p95,flush=True)
        target.write_text(json.dumps(data,separators=(",",":"))+"\n",encoding="utf8")
        errors = [r[1] for r in rows if r[1]!="ok"]
        if errors:
            print("rejected", [(r[1], r[6] if len(r)>6 else None) for r in rows if r[1]!="ok"][:5])
        assert all(err=="HTTPError429" for err in errors),errors[:5]
        time.sleep(1)


if __name__ == "__main__":
    main(Path(sys.argv[1]), sys.argv[2:] or ["4x16","8x64","16x96","16x96","8x64","16x96"])
