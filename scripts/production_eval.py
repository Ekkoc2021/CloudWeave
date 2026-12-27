"""Interleaved equal-work comparison on an isolated project, using a fixed-output model."""
from production_check import request, GUARD, policy, model, app, submit, finish, ADMIN
import json
import random
from pathlib import Path
import sys
import time


def main():
    original=request(GUARD)["config"]
    data={name:[] for name in ["inline","preview","reopen"]}
    rng=random.Random(14)
    payload="BOX14\n"+"\n".join("synthetic-%04d"%(i%400) for i in range(800))
    expected="\n".join(dict.fromkeys(payload.splitlines()))
    try:
        policy(isolatedTools=True,overflowChars=12000,summaryChars=256,retentionMinutes=30)
        key=app("compare",model("no-tool",tools=True),None,mode="AGENT",
                tools=["isolate_unique"],requiredTools=["isolate_unique"],timeoutSeconds=35)
        for trial in range(11):
            names=list(data)
            rng.shuffle(names)
            for name in names:
                policy(overflowChars=12000 if name=="inline" else 1024)
                start=time.perf_counter()
                run=finish(ADMIN,submit(key,payload))
                path="/v1/runs/"+run["runId"]
                if name=="reopen":
                    files=request(path+"/outputs")
                    content=request(path+"/outputs/"+files[0]["id"])["body"]
                    assert content==expected
                elapsed=round(1000*(time.perf_counter()-start))
                chars=int(run["answer"].split("=")[1])
                files=request(path+"/outputs")
                if name=="inline":
                    assert chars==len(expected) and not files, (chars,len(expected))
                else:
                    assert 256<chars<400 and len(files)==1
                    assert request(path+"/outputs/"+files[0]["id"])["body"]==expected
                trace=request(path+"/trace")
                assert len(trace["usage"])==2
                assert sum(s["stage"]=="tool" for s in trace["steps"])==1
                if trial:
                    data[name].append(dict(ms=elapsed,chars=chars,calls=2,ok=True))
            print("round",trial)
        for name,rows in data.items():
            ms=sorted(r["ms"] for r in rows)
            print(name,ms[4],ms[9],rows[0]["chars"])
        Path(sys.argv[1]).write_text(json.dumps(dict(seed=14,replicas=2,warmups=1,clients=1,
            inputChars=len(payload),outputChars=len(expected),samples=data),indent=2)+"\n","utf8",newline="\n")
    finally:
        policy(**original)


if __name__=="__main__":
    main()
