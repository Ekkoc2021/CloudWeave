"""Dedicated two-replica soak. Never pass real business credentials or customer data."""
import argparse
import hashlib
import json
import os
from pathlib import Path

from intelligence_check import INPUT, TAG, BASE, app, model, skill, version, provision
from saturation_check import run


def configure():
    provision()
    chat = model("no-tool", tools=True)
    vector = model("index-only")
    routes = []
    for prefix, name, terms, tools in [
            ("core", "常驻", [], ["biz_joint"]),
            ("repair", "抢修", ["抢修"], ["biz_joint","current_date"]),
            ("charge", "计费", ["计费"], ["current_date"])]:
        key = prefix + "-" + TAG
        version(key, skill(tools, name=name, summary=name, instructions="S22 "+name))
        routes.append(dict(ref=key+"@1", any=terms))
    plan = dict(skills="HYBRID", tools="HYBRID", embeddingRef=vector, minScore=.72,
                skillTopK=1, toolTopK=1, keywordFallback=False)
    agent = app("smartload", chat, None, mode="AGENT", timeoutSeconds=40,
                tools=["biz_joint","current_date"], requiredTools=["biz_joint"],
                inputNames=list(INPUT), studio=dict(skills=routes, discovery=plan))
    return agent, lambda idem: dict(message="S22 合成验收 复通 "+idem[:8], inputs=INPUT)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--seconds", type=int, default=3600)
    parser.add_argument("--clients", type=int, default=12)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    args=parser.parse_args()
    if (BASE!="http://127.0.0.1:8196" or os.getenv("CW_LOAD_PAIR")!="smart"
            or args.seconds%60 or args.jar.suffix!=".jar"):
        raise SystemExit("Use the disposable smart lab and full minutes")
    digest=hashlib.sha256(args.jar.read_bytes()).hexdigest()
    run(args.seconds,args.clients,args.output,workload=configure)
    data=json.loads(args.output.read_text("utf8"))
    data.update(synthetic=True,jarSha256=digest,
                workload="hybrid skill + tool discovery + authorized JSON lookup + cross-replica SSE + result")
    assert hashlib.sha256(args.jar.read_bytes()).hexdigest()==digest
    args.output.write_text(json.dumps(data,separators=(",",":"))+"\n",encoding="utf8")
