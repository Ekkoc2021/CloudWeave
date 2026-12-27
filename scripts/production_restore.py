"""Disposable databases only. Preserve the saved checkpoint outside both databases."""
import json
from pathlib import Path
import sys
import uuid
from workflow_check import model, app, publish, start, call, node, wait, decision, request, ROOT


def prepare(path):
    key=app("restore",model("ok"),None)
    flow=publish("drill",[call("a",key,next="stop"),node("stop","CHECKPOINT","b"),call("b",key)],timeout=1800)
    idem=uuid.uuid4().hex
    rid=start(flow,idem=idem)["id"]
    v=wait(rid,"PAUSED")
    assert len(v["tasks"])==1 and v["tasks"][0]["calls"]==1
    path.write_text(json.dumps(dict(key=flow,idem=idem,id=rid,task=v["tasks"][0],
                                    epoch=v["execution"]["epoch"])),"utf8")
    print("PASS durable boundary created with one charged child")


def verify(path):
    saved=json.loads(path.read_text("utf8"))
    rid=saved["id"]
    assert start(saved["key"],idem=saved["idem"])["id"]==rid
    restored=wait(rid,"PAUSED")
    assert restored["execution"]["epoch"]==saved["epoch"]
    assert restored["tasks"]==[saved["task"]]
    decision(restored["execution"],"RESUME")
    done=wait(rid)
    assert len(done["tasks"])==2 and done["tasks"][0]==saved["task"]
    assert sum(t["calls"] for t in done["tasks"])==2 and done["output"]=="OK [1]"
    decision(restored["execution"],"RESUME",status=409)
    print("PASS restored identity, idempotency, original checkpoint, charged calls 1+1, stale resume blocked")


if __name__=="__main__":
    {"prepare":prepare,"verify":verify}[sys.argv[1]](Path(sys.argv[2]))
