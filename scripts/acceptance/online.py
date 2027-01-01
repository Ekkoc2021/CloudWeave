"""Synthetic local integration. The same model fixture as api_delivery_check is required."""
import os
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
import api_delivery_check as api
from paired_observer import ISOLATED, observer_env


def audit(run, phase):
    subprocess.run(["java", "-cp", os.environ["CW_PG_DRIVER"], str(HERE / "ArchiveAudit.java"),
                    run["runId"], phase], check=True, timeout=115, env=observer_env(ledger=False))


def main():
    if not __debug__ or api.BASE != "http://127.0.0.1:58900" or os.getenv("CW_REHEARSAL_DB") not in ("cw_schema_105final", ISOLATED):
        raise SystemExit("Expected isolated 111 or 118 gateway and database")
    if os.getenv("CW_REHEARSAL_DB") == ISOLATED:
        subprocess.run(["java", "-cp", os.environ["CW_PG_DRIVER"], str(HERE / "ArchiveAudit.java"),
                        "check"], check=True, timeout=25, env=observer_env(ledger=False))
        assert api.call("/v1/me")["project"] == "line-a"
    config = dict(name="合成回放", kind="CHAT", model="fixture64", provider="local64",
                  maxTokens=512, tools=True, streaming=True, thinking=True)
    api.call("/admin/models/stream-" + api.TAG,
             dict(expectedRevision=0, config=config, enabled=True), method="PUT")
    api.publish(1, "AUTO", "STREAM", "STREAM", "STREAM")
    who = api.member(api.MEMBER)
    rows = api.invoke(who)
    run = rows[-1]["result"]["run"]
    events = "/v1/runs/" + run["runId"] + "/events"
    audit(run, "archived")
    actual = api.call(events, token=who)
    assert api.texts(actual, "answer.delta") == api.texts(rows, "answer.delta") != ""
    assert [e["seq"] for e in actual] == [e["seq"] for e in rows]
    api.call(events, token=api.member("other-" + api.TAG), code=404)
    print("PASS archived SSE ordering and owner isolation")
    path = "/v1/conversations/" + run["conversationId"] + "/memory?releaseId=" + run["releaseId"]
    assert api.call(path, token=who, method="DELETE")["erased"] == 1
    api.call(events, token=who, code=404)
    audit(run, "erased")


if __name__ == "__main__":
    main()
