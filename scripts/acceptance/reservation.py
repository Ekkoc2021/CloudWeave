"""A bounded two-database TCC drill. Only for the isolated line-a rehearsal behind port 58900."""
from http.client import HTTPConnection
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from cluster_check import Checks
from paired_observer import ISOLATED, observer_env


def audit(*args):
    source = ROOT / "services/reservation/scripts/LocalAudit.java"
    command = ["java", "-cp", os.environ["CW_PG_DRIVER"], str(source),
               os.environ["CW_LEDGER_HOME"], *args]
    process = subprocess.run(command, capture_output=True, text=True, timeout=25, env=observer_env(ledger=True))
    if process.returncode:
        raise RuntimeError("Ledger check failed. Inspect the isolated LocalAudit report.")
    return process.stdout


def main():
    if (not __debug__ or os.getenv("CW_SOAK") != "isolated"
            or os.getenv("CW_REHEARSAL_DB") not in ("cw_split87", "cw_accept87", "cw_schema_105final", ISOLATED)
            or os.getenv("CW_TEST_URL") != "http://127.0.0.1:58900"):
        raise SystemExit("Only an isolated gateway on 127.0.0.1:58900 is supported.")
    if os.getenv("CW_REHEARSAL_DB") == ISOLATED:
        # Check both ledger owners and the Online source before the first write.
        audit("check", "line-a")
    checks = Checks(lambda: HTTPConnection("127.0.0.1", 58900, timeout=45),
                    os.environ["CW_ADMIN_TOKEN"], os.environ["CW_SECOND_TOKEN"])
    assert checks.request("/v1/me")["project"] == "line-a"
    agent = checks.publish()
    normal, _ = checks.chat(agent)
    print("PASS normal invocation", normal)
    marker = re.search(r"change_id=([0-9a-f-]{36})", audit("freeze", "line-a"))
    if not marker:
        raise RuntimeError("Unexpected freeze result. The isolated cap expires after five minutes.")
    try:
        path = "/v1/agents/" + agent + "/runs"
        data = dict(message="合成专线额度拒绝")
        headers = {"Idempotency-Key": uuid.uuid4().hex}
        number = checks.request(path, data, expected=(202,), **headers)["runId"]
        status = "/v1/runs/" + number
        events = checks.request(status + "/events")
        run = checks.request(status)
        assert run["status"] == "failed" and run["error"]["code"] == "RESERVATION_DENIED"
        assert not run.get("answer") and events[-1]["type"] == "run.failed"
        assert checks.request(path, data, expected=(202,), **headers)["runId"] == number
        print("PASS denied before inference, stable run id", number)
    finally:
        audit("restore", "line-a", marker[1])
    restored, _ = checks.chat(agent)
    print("PASS restored invocation", restored)
    if os.getenv("CW_REHEARSAL_DB") in ("cw_accept87", "cw_schema_105final", ISOLATED):
        for attempt in range(12):
            report = audit("report", "line-a")
            if " active=0 pending=0" in report:
                break
            time.sleep(.5)
        assert " active=0 pending=0" in report and re.search(r"pairedCancelled=[1-9]", report)
        assert re.search(r"pairedReleased=[1-9]", report)
        assert "missingRun=0 missingRuntime=0 missingModel=0 mismatch=0 activeAfterTerminal=0" in report
        print(report.strip())
    for run_id, expected in ((normal, "RELEASED"), (number, "CANCELLED"), (restored, "RELEASED")):
        print(audit("pair", "line-a", run_id, expected).strip().splitlines()[-1])


if __name__ == "__main__":
    main()
