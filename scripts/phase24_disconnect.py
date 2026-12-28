"""Run with phase24_transport.py --inject in the disposable synthetic lab only."""
import argparse
import json
from pathlib import Path
from urllib.request import urlopen
from resilience_check import app, model, policy, run
from smoke import BASE, TAG, request


def stats():
    with urlopen("http://127.0.0.1:18194/transport24",timeout=4) as resp:
        return json.load(resp)


def scenario(key,marker,expect,tool_count):
    failed = expect[-1] != "OK"
    attempts,frames,rid = run(key,"S22 S24_"+marker+"_"+TAG,
                              expected="failed" if failed else "completed",
                              code="MODEL_CONNECTION" if failed else None)
    assert attempts == expect,attempts
    calls = [e["name"] for e in frames if e["type"]=="studio.tool"]
    assert calls == ["current_date"]*tool_count,calls
    charges=request("/v1/runs/"+rid+"/trace")["usage"]
    assert len(charges)==len(expect) and all(c["outcome"] in ("OK","ERROR") for c in charges)
    assert sum(c["outcome"]=="ERROR" for c in charges)==1
    return dict(attempts=attempts,tools=calls,charges=len(charges),terminal=frames[-1]["type"])


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--out",required=True,type=Path)
    args=parser.parse_args()
    if BASE!="http://127.0.0.1:8196":
        raise SystemExit("use the dedicated loopback agent lab")
    before=stats()
    chat=model("no-tool",tools=True)
    retry=policy("transient",attempts=2,retryOn=["CONNECTION"])
    settings=dict(mode="AGENT",studio=dict(skills=[]),tools=["current_date"],requiredTools=["current_date"])
    once=app("direct",chat,None,**settings)
    twice=app("recovery",chat,retry,**settings)
    data=dict(direct=scenario(once,"BEFORE_DIRECT",["MODEL_CONNECTION"],0),
              recovered=scenario(twice,"BEFORE_RETRY",["MODEL_CONNECTION","OK","OK"],1),
              protected=scenario(twice,"AFTER_TOOL",["OK","MODEL_CONNECTION"],1))
    data["drops"]=stats()["drops"]-before["drops"]
    assert data["drops"]==3
    args.out.write_text(json.dumps(data,indent=2)+"\n",encoding="utf8")
    print("PASS model disconnect before tool, recovery, no tool replay, exact charges")
