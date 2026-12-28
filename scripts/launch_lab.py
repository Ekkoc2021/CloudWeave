"""Disposable lab helpers. Run only with fresh synthetic accounts behind local forwards."""
import hashlib
import json
import math
import os
import uuid
from pathlib import Path
from urllib.request import urlopen

from smoke import BASE, OTHER, request
from intelligence_check import INPUT
from resilience_check import model, app
from retrieval_check import config, plan, put

ROOT = Path(__file__).resolve().parents[1]
PORTS = (8196, 8197)
QUOTA = "/admin/governance"
JAR = "cloudweave-server-0.1.0-SNAPSHOT.jar"


def guard():
    if (BASE != "http://127.0.0.1:8196" or os.getenv("CW_SOAK") != "isolated"
            or os.getenv("CW_LOAD_PAIR") != "smart" or not __debug__):
        raise SystemExit("Use dedicated CW_SOAK=isolated, CW_LOAD_PAIR=smart, CW_TEST_URL at 8196")
    for p in PORTS:
        with urlopen(f"http://127.0.0.1:{p}/actuator/health/readiness",timeout=5) as response:
            assert json.load(response)["status"]=="UP"


def prepare(smart=None):
    from intelligence_soak import configure
    guard()
    if not smart:
        smart, _ = configure()
    tag=uuid.uuid4().hex[:9]
    kb, strategy = "kb-"+tag, "lex-"+tag
    # configure() has already registered index-only for this process tag.
    # Reuse its pinned revision instead of trying to insert that key twice.
    spec=request("/admin/agents/"+smart)["spec"]
    vector=spec["studio"]["discovery"]["embeddingRef"]
    if not vector.startswith("index-only-") or not vector.endswith("@1"):
        raise ValueError("expected the isolated vector fixture")
    put(kb,"policy","CWREF25 受理专线报障后，先核验工单归属，确认授权后再查询进展。",vector)
    plan(strategy,config("KEYWORD"))
    simple=app("short",model("ok"),None)
    peer="peer-"+tag
    request("/admin/models/"+peer,dict(expectedRevision=0,enabled=True,config=dict(
        name="ok",provider="lab",model="ok",kind="CHAT",tools=False,streaming=False,
        maxTokens=256)),"PUT",token=OTHER)
    path="/admin/agents/"+peer
    spec=dict(name=peer,mode="CHAT",instructions="Answer concisely",description="fixture",
              modelRef=peer+"@1",historyTurns=0,topK=3,timeoutSeconds=15)
    request(path,dict(expectedRevision=0,spec=spec),"PUT",token=OTHER)
    request(path+"/publish",dict(revision=1),token=OTHER)
    return dict(smart=smart,short=simple,peer=peer,kb=kb,ref=strategy+"@1")


def change(snapshot, **fields):
    return request(QUOTA,dict(expectedRevision=snapshot["revision"],enabled=True,
                              config={**snapshot["config"],**fields}),"PUT")


def record(path, obj):
    with Path(path).open("x",encoding="utf8",newline="\n") as f:
        f.write(json.dumps(obj,ensure_ascii=False,separators=(",",":"),allow_nan=False)+"\n")


def digest(jar):
    return hashlib.sha256(Path(jar).read_bytes()).hexdigest()


def stats(series):
    values=sorted(series)
    if not values:
        return {}
    return {"p"+str(p): values[math.ceil(p*len(values)/100)-1] for p in (50,95,99)}


def request_body(smart):
    if smart:
        return dict(message="S22 合成验收 复通 "+uuid.uuid4().hex[:8],inputs=INPUT)
    return dict(message="合成验收 测试专线 "+uuid.uuid4().hex[:8])
