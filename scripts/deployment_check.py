"""Synthetic local regression for deployment generations and evidence binding.

Use only CW_SOAK=isolated, a disposable database, deploy/test-resilience.json, model_fixture
and the loopback service named by CW_TEST_URL. Optional --gate requires a fresh database,
a separate CW_REVIEW_TOKEN and these server options:
  --cw.evaluation.plans-enabled=true --cw.evaluation.plans-min-seconds=1
  --cw.release.evaluation-gates=line-a/release-main=release-shadow
Optional --canary requires --cw.release.canary-only=line-a/release-canary
For a repeat on the same database use --name NAME and server mappings with NAME-...
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import os
import re
import time
import uuid

from evaluation_check import Client, local_environment
from evaluation_live import make_suite, submit, wait
from resilience_check import model
from smoke import TAG, request


def config(ref, instructions="first"):
    return dict(name="合成专线助手", mode="CHAT", instructions=instructions, description="synthetic",
                modelRef=ref, historyTurns=0, topK=3, timeoutSeconds=15)


def save(path, rev, spec):
    return request(path, dict(expectedRevision=rev, spec=spec), "PUT")


def publish(path, revision, generation, status=200, **extra):
    return request(path+"/publish", dict(revision=revision, expectedDeploymentVersion=generation,
                                         **extra), status=status)


def race(task):
    def attempt(_):
        try:
            task()
        except AssertionError as error:
            assert error.args[0][1] == 409, error
            return 409
        return 200
    with ThreadPoolExecutor(4) as pool:
        assert sorted(pool.map(attempt, range(4))) == [200, 409, 409, 409]


def changes(ref):
    key = "deployment-"+TAG
    path = "/admin/agents/"+key
    assert save(path, 0, config(ref))["deploymentVersion"] == 0
    first = publish(path, 1, 0)["id"]
    assert save(path, 1, config(ref, "second"))["deploymentVersion"] == 1
    race(lambda: publish(path, 2, 1))
    second = request(path)["activeId"]
    assert second != first
    request(path+"/rollback", dict(releaseId=first), status=400)
    race(lambda: request(path+"/rollback", dict(releaseId=first, expectedDeploymentVersion=2)))
    publish(path, 2, 1, status=409)
    request(path+"/publish", dict(revision=2), status=409)
    assert request(path)["activeId"] == first
    assert request(path)["deploymentVersion"] == 3
    request(path+"/rollback", dict(releaseId=second, expectedDeploymentVersion=3), status=409)
    assert len(request(path+"/releases")) == 2
    assert request(path+"/releases?limit=1")[0]["revision"] == 2
    assert request(path+"/releases?limit=1&beforeRevision=2")[0]["revision"] == 1
    request(path+"/releases?limit=101",status=400)
    print("PASS four-way publish and rollback, ABA, omitted generation, rejected roll-forward")

    def change(action, version, generation, status=200):
        return request("/admin/rollouts/"+key,
                       dict(action=action, expectedVersion=version, expectedDeploymentVersion=generation,
                            draftRevision=3, percent=10, minimum=20, maxError=5), "PUT", status=status)

    save(path, 2, config(ref, "third"))
    candidate = change("START", 0, 3)["rollout"]["candidate"]
    change("PROMOTE", 1, 4, status=409)
    publish(path, 3, 4, status=409)
    request(path+"/rollback", dict(releaseId=candidate, expectedDeploymentVersion=4), status=409)
    assert request("/admin/rollouts/"+key)["rollout"]["status"] == "ACTIVE"
    change("STOP", 1, 4)
    publish(path, 3, 3, status=409)
    save(path, 3, config(ref, "fourth"))
    live = publish(path, 4, 5)["id"]
    allowed = {r["id"] for r in request(path+"/releases") if r["rollbackAllowed"]}
    assert allowed == {first, second}
    request(path+"/rollback", dict(releaseId=candidate, expectedDeploymentVersion=6), status=409)
    assert request(path)["activeId"] == live
    print("PASS active rollout, early promotion, stale generation after STOP, staged-only rollback denied")


def gate(ref, port, tokens, name):
    admin = Client(port, tokens[0])
    reviewer = Client(port, os.environ["CW_REVIEW_TOKEN"])
    plans = admin.call("/plans")
    assert plans["minimum"] == 1 and plans["enabled"]
    target, mirror, base = name+"-main", name+"-shadow", "baseline-"+TAG
    path = "/admin/agents/"+target
    for key in (target, mirror, base):
        request("/admin/agents/"+key, status=404)
    for key in (mirror, base):
        other = "/admin/agents/"+key
        save(other, 0, config(ref, key))
        publish(other, 1, 0)
    assert save(path, 0, config(ref, "unverified"))["requiresEvaluation"]
    publish(path, 1, 0, status=409)
    suite = make_suite(admin, [dict(id="q1", message="synthetic", expected=["OK"])])
    before, current = [wait(admin, submit(admin, suite, key))["job"] for key in (base, mirror)]
    plan = admin.call("/plans", dict(baseline=current["id"], risk="HIGH", intervalSeconds=1,
                                     slots=3, samplePercent=100, tokenBudget=1000))
    proof = dict(candidate=current["id"], baseline=before["id"], plan=plan["id"],
                 suite=suite, release=current["releaseId"])
    publish(path, 1, 0, status=409, evidence=proof)
    save(path, 1, config(ref, mirror))
    publish(path, 2, 0, status=409, evidence=proof)
    admin.call("/jobs/"+current["id"]+"/review", dict(baseline=before["id"], decision="ACCEPT",
                                                      note="isolated comparison"))
    reviewer.call("/plans/"+plan["id"]+"/approve", {})
    until = time.monotonic()+180
    while time.monotonic() < until:
        time.sleep(2)
        record = next(p for p in admin.call("/plans")["plans"] if p["id"] == plan["id"])
        assert record["state"] not in ("ALERT", "STOPPED"), (record["state"], record["notice"])
        if record["state"] == "DONE" and not record["running"]:
            break
    else:
        raise AssertionError(("repeat evaluation timeout", record["state"], record["slot"]))
    assert admin.call("/admission", proof)["passed"]
    publish(path, 2, 0, status=409, evidence=dict(proof, release=str(uuid.uuid4())))
    save(path, 2, config(ref, "different"))
    publish(path, 3, 0, status=409, evidence=proof)
    save(path, 3, config(ref, mirror))
    live = publish(path, 4, 0, evidence=proof)["id"]
    assert request(path)["activeId"] == live and len(request(path+"/releases")) == 1
    save(path, 4, config(ref, mirror))
    publish(path, 5, 1, status=409, evidence=proof)
    print("PASS protected publication, independent plan, exact mirror, invalid release and stale baseline")


def canary(ref, name):
    key = name+"-canary"
    path = "/admin/agents/"+key
    request(path, status=404)
    draft = save(path, 0, config(ref))
    assert draft["canaryLimits"] == dict(minimum=20, maxError=5, maxPercent=10)
    first = publish(path, 1, 0)["id"]
    save(path, 1, config(ref, "candidate"))
    publish(path, 2, 1, status=409)

    def change(action, version, generation, status=200, **options):
        body = dict(action=action, expectedVersion=version, expectedDeploymentVersion=generation,
                    draftRevision=2, percent=10, minimum=20, maxError=5)
        return request("/admin/rollouts/"+key, {**body, **options}, "PUT", status=status)

    for invalid in (dict(percent=99), dict(minimum=1), dict(maxError=100)):
        change("START", 0, 1, status=409, **invalid)
    change("START", 0, 1)
    change("WEIGHT", 1, 2, percent=11, status=409)
    adjusted = change("WEIGHT", 1, 2, percent=5, minimum=1, maxError=100)["rollout"]
    assert (adjusted["percent"], adjusted["minimum"], adjusted["maxError"]) == (5, 20, 5)
    change("PROMOTE", 2, 3, minimum=1, maxError=100, status=409)
    change("STOP", 2, 3)
    publish(path, 2, 4, status=409)
    assert request(path)["activeId"] == first
    print("PASS mandatory canary, sample floor, error and weight caps, persistent thresholds and STOP")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--gate", action="store_true")
    parser.add_argument("--canary", action="store_true")
    parser.add_argument("--name", default="release")
    args = parser.parse_args()
    if not re.fullmatch("[a-z][a-z0-9-]{0,47}", args.name):
        parser.error("invalid test prefix")
    port, tokens = local_environment()
    primary = model("ok")
    changes(primary)
    if args.gate:
        gate(primary, port, tokens, args.name)
    if args.canary:
        canary(primary, args.name)
