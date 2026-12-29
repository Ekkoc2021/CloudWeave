"""Local synthetic acceptance test. Requires default admission rules and the test plan cadence."""
import os
from pathlib import Path
import subprocess
import sys
import time
import uuid

from evaluation_check import Client, local_environment
from evaluation_live import make_suite, submit, wait


def main():
    port, tokens = local_environment()
    from resilience_check import app, model
    admin = Client(port, tokens[0])
    assert admin.call("/plans")["minimum"] == 1
    ref = model("ok")
    suite = make_suite(admin, [dict(id="q1", message="synthetic", expected=["OK"])])
    before, current = [wait(admin, submit(admin, suite, app(key, ref, None)))["job"]
                       for key in ("base", "current")]
    verify_pinned(suite, before, current)


def verify_pinned(suite, before, current):
    """Reuse the CI gate against a pair of completed LIVE jobs on the same synthetic suite."""
    port, tokens = local_environment()
    admin, member, other = [Client(port, token) for token in tokens]
    reviewer = Client(port, os.environ["CW_REVIEW_TOKEN"])
    assert admin.call("/plans")["minimum"] == 1
    assert before["releaseId"] != current["releaseId"]
    spec = dict(baseline=current["id"], risk="HIGH", intervalSeconds=1,
                slots=3, samplePercent=100, tokenBudget=1000)
    plan = admin.call("/plans", spec)
    assert plan["target"]["releaseId"] == current["releaseId"]
    payload = dict(candidate=current["id"], baseline=before["id"], plan=plan["id"],
                   suite=suite, release=current["releaseId"])
    path = "/admission"
    member.call(path, payload, expect=403)
    reviewer.call(path, payload, expect=404)
    other.call(path, payload, expect=404)
    admin.call(path, dict(payload, release=str(uuid.uuid4())), expect=409)
    admin.call(path, dict(payload, minimumRuns=0), expect=400)
    assert len(admin.call(path, payload)["blockers"]) >= 2

    def cli(code):
        cmd = [sys.executable, "-B", str(Path(__file__).with_name("evaluation_admission.py"))]
        for key, value in payload.items():
            cmd += ["--"+key, value]
        env = dict(os.environ, CW_EVAL_ORIGIN=os.environ["CW_TEST_URL"], CW_EVAL_TOKEN=tokens[0])
        assert subprocess.run(cmd, env=env, timeout=45).returncode == code

    cli(1)
    admin.call("/jobs/"+current["id"]+"/review", dict(baseline=before["id"], decision="ACCEPT",
                                                    note="isolated synthetic"))
    cli(1)
    reviewer.call("/plans/"+plan["id"]+"/approve", {})
    until = time.monotonic()+45
    while time.monotonic() < until:
        if admin.call(path, payload)["passed"]:
            break
        time.sleep(.5)
    else:
        raise AssertionError("expected successful repeated evaluation")
    cli(0)
    print("PASS role, grant, fields, original decision, plan countersign, pinned release and CI codes")


if __name__ == "__main__":
    main()
