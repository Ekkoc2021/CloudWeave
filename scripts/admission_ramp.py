"""Closed-loop load staircase after retiring the old container. Dedicated fixture environment."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import json
import os
import sys
import time
import urllib.error

import admission_soak as soak
from smoke import BASE
from resilience_check import app, model

ORIGINS=("http://127.0.0.1:18187","http://127.0.0.1:18188")


def run(path, key, i):
    t=time.perf_counter()
    outcome="ok"
    try:
        soak.attempt(i%2,path,key,False)
    except urllib.error.HTTPError as e:
        if e.code!=429:
            raise
        outcome=json.load(e)["code"]
    return [i%2,"direct",round((time.perf_counter()-t)*1000),outcome]


def main(target):
    if BASE!=ORIGINS[0] or os.environ.get("CW_SOAK")!="isolated":
        raise SystemExit("Disposable replicas required")
    soak.ORIGINS=ORIGINS
    key=app("ramp",model("ok"),None,timeoutSeconds=25)
    path="/v1/agents/"+key+"/runs"
    for i in range(4):
        assert run(path,key,i)[3]=="ok"
    results={}
    for clients in [1,4,8,16]:
        started=time.perf_counter()
        with ThreadPoolExecutor(clients) as pool:
            rows=list(pool.map(lambda i:run(path,key,i),range(64)))
        elapsed=time.perf_counter()-started
        outcome=Counter(r[3] for r in rows)
        summary=soak.summary(rows)
        results[str(clients)]=dict(summary=summary,seconds=round(elapsed,3),outcomes=dict(outcome),
                successfulPerSecond=round(summary["success"]/elapsed,2),samples=rows)
        print(clients,summary,dict(outcome),results[str(clients)]["successfulPerSecond"])
        assert summary["success"]>0
        time.sleep(2)
    Path(target).write_text(json.dumps(results,separators=(",",":"))+"\n",encoding="utf8")


if __name__=="__main__":
    main(sys.argv[1])
