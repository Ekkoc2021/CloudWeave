"""Simulated handoff. Run after evaluation_endurance.py on the same isolated two replicas."""
import argparse
import json
import os
import time
import uuid
import zlib
from pathlib import Path

from access_check import finish
from evaluation_admission_check import verify_pinned
from evaluation_check import draft
from evaluation_field import clients, save
from evaluation_live import make_suite, submit, wait
from intelligence_check import INPUT
from launch_lab import digest, guard, request_body
from production_check import alternate, canary, configure, drain
from resilience_check import model
from smoke import ADMIN, request

TOOL_PATH = ["search_tools", "biz_joint"]


def check_release(admin, suite, key, release):
    job = wait(admin, submit(admin, suite, key))
    assert job["job"]["releaseId"] == release
    assert job["report"]["passed"] and len(job["samples"]) == 1
    row = job["samples"][0]["trace"]
    assert row["tools"] == TOOL_PATH and row["status"] == "completed"
    return job["job"]


def handoff(admin, key):
    spec = draft()
    spec.update(name="合成工单 | 受控查单", questions=[dict(
        id="restore", message="S22 合成验收 复通", inputs=INPUT, expected=["OK"],
        tools=TOOL_PATH, abstain=False)])
    spec["policy"]["requiredMetrics"].extend(["tools", "planning"])
    suite = admin.call("/suites", spec)["id"]
    path = "/admin/agents/" + key
    existing = request(path)
    before = existing["activeId"]
    baseline = check_release(admin, suite, key, before)
    actor_bucket = zlib.crc32(("line-a\n" + key + "\nmaintainer").encode()) % 100
    if actor_bucket == 99:
        raise SystemExit("This fixture account is in the permanent control cohort. Keep it on stable.")
    revision = existing["revision"]
    config = dict(existing["spec"], instructions="合成宽带查单。核对归属后再查工单，恢复时间待确认。")
    request(path, dict(expectedRevision=revision, spec=config), "PUT")
    # The isolated account must land in the canary. No random population or external traffic.
    percent = actor_bucket + 1
    trial = configure(key, "START", percent=percent, revision=revision+1)["rollout"]
    assert trial["stable"] == before and trial["candidate"] != before
    endpoint = "/v1/agents/" + key + "/runs"
    try:
        configure(key, "PROMOTE", trial["version"], status=409)
        body = request_body(True)
        first = request(endpoint, body, status=202, **{"Idempotency-Key": uuid.uuid4().hex})
        second = alternate(endpoint, request_body(True), 202)
        for row in (first, second):
            result = finish(ADMIN, row)
            assert result["releaseId"] == trial["candidate"] and "OK" in result["answer"]
        result = configure(key, "PROMOTE", trial["version"])
    except Exception:
        configure(key, "STOP", trial["version"])
        raise
    assert result["candidate"]["ok"] == 2
    active = request(path)["activeId"]
    assert active == trial["candidate"] == alternate(path)["activeId"]
    # This LAB promotion has no real users. Scheduled jobs are not allowed to call tools.
    # Explicitly check the negative path rather than substituting a different agent's CI result.
    current = check_release(admin, suite, key, active)
    assert baseline["releaseId"] != current["releaseId"]
    return ticket_boundary(admin, key, current, percent)


def ticket_boundary(admin, key, current, percent):
    assert request("/admin/agents/"+key)["activeId"] == current["releaseId"]
    admin.call("/plans", dict(baseline=current["id"], risk="HIGH", intervalSeconds=1,
                              slots=3, samplePercent=100, tokenBudget=1000), expect=400)
    return dict(sameAgent=True, sameSuite=True, distinctReleases=True, canaryOk=2,
                fixtureBucket=percent-1, fixturePercent=percent, tools=TOOL_PATH,
                earlyPromotionBlocked=True, scheduledStatus=400, admission="BLOCKED")


def chat_gate(admin):
    suite = make_suite(admin, [dict(id="reply", message="请说明工单是否已受理", expected=["OK"])])
    results = []

    def capture(key, release):
        detail = wait(admin, submit(admin, suite, key))
        assert detail["report"]["passed"] and detail["job"]["releaseId"] == release
        results.append(detail["job"])

    canary(model("ok"), observe=capture)
    before, current = results
    assert before["agentKey"] == current["agentKey"]
    verify_pinned(suite, before, current)
    assert request("/admin/agents/"+current["agentKey"])["activeId"] == current["releaseId"]
    return dict(sameAgent=True, sameSuite=True, distinctReleases=True, tools=[],
                ciExitCodes=[1, 1, 0], repeatedLive=3)


def finish_drill(admin, manifest, gate, output, started):
    chat = chat_gate(admin)
    drain(manifest["keys"]["short"])
    guard()
    save(output, dict(synthetic=True, externalTraffic=False, jarSha256=manifest["jar"],
                      ticket=gate, chat=chat, independentRollbackDrill="TRIPPED then stable, manual STOP",
                      pinnedWorkflow=True, replayPinned=True, drain=[503, 200], bothReady=True,
                      elapsedSeconds=round(time.monotonic()-started, 3)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aliases", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--jar", type=Path, required=True)
    args = parser.parse_args()
    if os.getenv("CW_LAB_SERIES") != "54" or args.output.exists():
        raise SystemExit("Use the stage 54 pair and a new output path")
    guard()
    manifest = json.loads(args.aliases.read_text("utf8"))
    assert manifest["jar"] == digest(args.jar)
    keys = manifest["keys"]
    admin = clients()[0]
    assert admin.call("/plans")["minimum"] == 1
    started = time.monotonic()
    gate = handoff(admin, keys["smart"])
    finish_drill(admin, manifest, gate, args.output, started)


if __name__ == "__main__":
    main()
