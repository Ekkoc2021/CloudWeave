"""Explicit live opt-in only. Two synthetic calls, no real customer data."""
import sys
from workflow_check import app, call, node, start, publish, wait, job

if __name__ == "__main__":
    if sys.argv[1:] != ["--live"]:
        raise SystemExit("Supply --live to spend model quota on two synthetic calls")
    a, b = [app("live-"+k, None, None, timeoutSeconds=85) for k in ("line","device")]
    tasks = [job(a,"请只回复字符串 LINE101"),job(b,"请只回复字符串 MODEM202")]
    key = publish("live",[node("both","PARALLEL",jobs=tasks,merge="LINES")], timeout=150)
    view = wait(start(key,"合成测试，无真实工单")["id"],seconds=155)
    result = view["output"]
    assert 0<=result.find("LINE101")<result.find("MODEM202")
    assert len(view["tasks"])==2
    print("PASS live ordered join, calls",sum(t["calls"] for t in view["tasks"]),
          "tokens",sum(t["tokens"] for t in view["tasks"]))
