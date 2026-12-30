"""Disposable loopback lab, model_fixture.py + test-resilience.json. No paid requests."""
import os
import uuid
from concurrent.futures import ThreadPoolExecutor

import access_check as members
from deployment_check import config, publish, save
from evaluation_check import Client, draft, local_environment
from evaluation_live import wait
from resilience_check import model
from smoke import TAG, OTHER, VIEWER, request


def main():
    port, tokens = local_environment()
    client = Client(port, tokens[0])
    key = "gate-" + TAG
    path = "/admin/agents/" + key
    gate = path + "/regression"
    contract = "/v1/agents/" + key + "/contract"
    ref = model("ok")
    save(path, 0, config(ref))

    def suite(expected, existing=None):
        data = draft()
        data["questions"] = [
            dict(id="q" + str(i), message="Synthetic line check " + str(i),
                 expected=[expected], abstain=False) for i in range(3)
        ]
        if existing:
            data.update(key=existing["key"], expectedRevision=existing["revision"])
        return client.call("/suites", data)

    def bind(s, revision, status=200):
        return request(gate, dict(expectedRevision=revision, enabled=True,
                                  suiteId=s["id"], maxAgeMinutes=15), "PUT", status=status)

    passing = suite("OK")
    failing = suite("TEST_MISSING_221")
    request(gate, token=VIEWER, status=403)
    request(gate, token=OTHER, status=404)
    assert request(gate)["state"] == "OFF"
    assert bind(passing, 0)["state"] == "READY"
    bind(failing, 0, 409)
    request(gate, dict(expectedRevision=1, enabled=True, suiteId=passing["id"],
                       judgeKey=key), "PUT", status=400)
    if os.getenv("CW_REVIEW_TOKEN"):
        other = request(gate, token=os.environ["CW_REVIEW_TOKEN"])
        assert other["state"] == "OTHER_OWNER" and not other.get("suiteId") and not other.get("jobId")
        request(gate, dict(expectedRevision=1, enabled=True, suiteId=passing["id"]),
                "PUT", token=os.environ["CW_REVIEW_TOKEN"], status=404)
    print("PASS project, role, creator scope, independent judge and binding CAS")

    first = publish(path, 1, 0, 409)
    assert first["code"] == "REGRESSION_PENDING"
    request(contract, status=404)
    start = dict(expectedRevision=1, revision=1, expectedDeploymentVersion=0)
    with ThreadPoolExecutor(4) as pool:
        attempts = list(pool.map(lambda _: request(gate + "/run", start), range(4)))
    ids = {row["jobId"] for row in attempts}
    assert len(ids) == 1
    job_id = ids.pop()
    report = wait(client, {"id": job_id})
    assert report["report"]["passed"] and report["job"]["mode"] == "LIVE"
    state = request(gate)
    assert state["state"] == "PASSED", (state["state"], state["reason"])
    # Even a project owner cannot grant this unpublished agent to a new member.
    member = members.MEMBERS + "/gate-reader-" + TAG
    members.save(member, members.profile(members.scope([key])), status=400)
    for caller in (VIEWER, tokens[0]):
        request(contract, token=caller, status=404)
        members.start(caller, key, status=404)
        request("/v1/agents/" + key + "/invoke?stream=false", dict(message="synthetic"),
                token=caller, status=404, **{"Idempotency-Key": uuid.uuid4().hex})
    request("/v1/agents/" + key + "/runs", dict(message="synthetic"), token=tokens[0],
            status=400, **{"Idempotency-Key": "ev:" + job_id + ":0"})
    request(path + "/rollback", dict(releaseId=report["job"]["releaseId"],
                                     expectedDeploymentVersion=0), status=409)
    version = publish(path, 1, 0)["id"]
    members.save(member, members.profile(members.scope([key])))
    reader = members.rotate(member)
    assert request(contract, token=reader)["releaseId"] == version
    assert report["job"]["releaseId"] == version == request(contract)["releaseId"]
    assert sum(j["agentKey"] == key for j in client.call("/jobs") if j.get("agentKey")) == 1
    print("PASS first publish deferred, four retries one LIVE job, no early traffic, pinned activation")

    save(path, 1, config(ref, "updated synthetic version"))
    assert request(gate)["state"] == "READY"
    request(gate + "/run", start, status=409)
    bind(failing, 1)
    stale = dict(expectedRevision=1, revision=2, expectedDeploymentVersion=1)
    request(gate + "/run", stale, status=409)
    assert publish(path, 2, 1, 409)["code"] == "REGRESSION_PENDING"
    failed = request(gate)["jobId"]
    assert not wait(client, {"id": failed})["report"]["passed"]
    assert request(gate)["state"] == "FAILED"
    assert publish(path, 2, 1, 409)["code"] == "REGRESSION_FAILED"
    assert request(gate)["jobId"] == failed and request(contract)["releaseId"] == version
    assert request(contract, token=reader)["releaseId"] == version
    rollout = dict(action="START", expectedVersion=0, expectedDeploymentVersion=1,
                   draftRevision=2, percent=10, minimum=20, maxError=5)
    result = request("/admin/rollouts/" + key, rollout, "PUT", status=409)
    assert result["code"] == "REGRESSION_FAILED"
    print("PASS failed suite blocks direct and canary paths, no automatic retry or route switch")

    retry = request(gate + "/run", dict(expectedRevision=2, revision=2, expectedDeploymentVersion=1))
    assert retry["jobId"] != failed
    wait(client, {"id": retry["jobId"]})
    replacement = suite("OK", failing)
    assert request(gate)["state"] == "NOT_READY"
    bind(failing, 2, 400)
    bind(replacement, 2)
    assert publish(path, 2, 1, 409)["code"] == "REGRESSION_PENDING"
    valid = wait(client, {"id": request(gate)["jobId"]})
    assert valid["report"]["passed"]
    assert publish(path, 2, 1)["id"] == valid["job"]["releaseId"]
    assert request(gate, dict(expectedRevision=3, enabled=False), "PUT")["state"] == "OFF"
    print("PASS manual retry, immutable suite revision, rebinding, activation and disabling")


if __name__ == "__main__":
    main()
