"""Isolated loopback only. Authorize synthetic lookup_ticket/WO-21 using independent identities."""
import json
import math
import os
import statistics
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from access_check import MEMBERS, finish, profile, rotate, save, scope
from capability_check import fixture
from evaluation_check import local_environment
from resilience_check import model
from smoke import ADMIN, OTHER, TAG, request


def change(revision, mode):
    return dict(expectedRevision=revision, ttlSeconds=900,
                rules=[dict(tool="lookup_ticket", mode=mode)])


def message(obj="WO-21"):
    return dict(message="MCP09", inputs={"workOrderId": obj})


def decide(ticket, identity, action="APPROVE", status=200):
    return request("/admin/tool-approvals/"+ticket["id"]+"/decisions",
                   dict(expectedVersion=ticket["version"], action=action, reason="verified lab object"),
                   token=identity, status=status)


def trial(key, voters, negative=False):
    base = "/v1/agents/"+key
    headers = {"Idempotency-Key": uuid.uuid4().hex}
    body = message()
    start = time.perf_counter()
    if voters:
        assert request(base+"/runs", body, status=409, **headers)["code"] == "TOOL_APPROVAL_REQUIRED"
        ticket = request(base+"/tool-approvals", body, **headers)
        if negative:
            decide(ticket, ADMIN, status=403)
            decide(ticket, OTHER, status=404)
            request("/v1/tool-approvals/"+ticket["id"], token=OTHER, status=404)
            request(base+"/tool-approvals", message("WO-22"), status=409, **headers)
        assert ticket["required"] == len(voters)
        for voter in voters:
            ticket = decide(ticket, voter)
        assert ticket["status"] == "APPROVED"
        if negative:
            request(base+"/runs", message("WO-22"), status=409, **headers)
            with ThreadPoolExecutor(5) as pool:
                jobs = list(pool.map(lambda _: request(base+"/runs", body, status=202, **headers), range(5)))
            assert len({item["runId"] for item in jobs}) == 1
    run = request(base+"/runs", body, status=202, **headers)
    admitted = time.perf_counter()
    finish(ADMIN, run)
    done = time.perf_counter()
    if voters:
        assert request("/v1/tool-approvals/"+ticket["id"])["status"] == "USED"
    return [round(1000*(admitted-start), 2), round(1000*(done-start), 2)]


def main():
    local_environment()
    if not (__debug__ and "lookup_ticket" in request("/admin/tools")):
        raise SystemExit("Disposable test-resilience.json with loopback MCP required")
    fixture("normal")
    peer = os.environ["CW_REVIEW_TOKEN"]
    ref = model("no-tool", tools=True)
    agents = {}
    for mode in ("AUTO", "SINGLE", "DUAL", "DENY"):
        name = "recheck-"+mode.lower()+"-"+TAG
        path = "/admin/agents/"+name
        spec = dict(name="查单 "+mode, mode="AGENT", description="synthetic only", instructions="Use MCP09",
                    modelRef=ref, historyTurns=0, topK=3, timeoutSeconds=20, tools=["lookup_ticket"],
                    requiredTools=["lookup_ticket"], inputNames=["workOrderId"])
        body = dict(expectedRevision=0, spec=spec, policy=change(0, mode))
        request(path+"/configured-draft", {**body, "policy":change(1, mode)}, "PUT", status=409)
        request(path, status=404)
        result = request(path+"/configured-draft", body, "PUT")
        assert result["policy"]["revision"] == 1 and result["draft"]["revision"] == 1
        request(path+"/publish", dict(revision=1, expectedDeploymentVersion=0))
        agents[mode] = name
    member = MEMBERS+"/operator-"+TAG
    save(member, profile(scope([agents["DUAL"]], objects=["lookup_ticket/WO-21"]), "ADMIN"))
    reviewer = rotate(member)
    voters = {"AUTO": [], "SINGLE":[peer], "DUAL":[reviewer, peer]}
    request("/v1/agents/"+agents["DENY"]+"/runs", message(), status=403,
            **{"Idempotency-Key":uuid.uuid4().hex})
    assert fixture()["calls"] == 0
    trial(agents["DUAL"], voters["DUAL"], True)
    assert fixture()["calls"] == 1
    print("PASS atomic rollback, DENY, DUAL, independent reviewers, changed object rejected, 5 retries -> 1 MCP")
    if os.environ.get("CW_FUNCTIONAL_ONLY") == "1":
        for mode in voters:
            trial(agents[mode], voters[mode])
        assert fixture()["calls"] == 4
        print("PASS AUTO, SINGLE and DUAL dispatched once each")
        return
    samples = {key:[] for key in voters}
    modes = list(samples)
    for rnd in range(10):
        for mode in modes[rnd%3:]+modes[:rnd%3]:
            item = trial(agents[mode], voters[mode])
            if rnd:
                samples[mode].append(item)
    assert fixture()["calls"] == 31
    out = dict(units=["HTTP start to accepted ms","HTTP start to terminal ms"],
               workload="1 warmup + 9 measured per strategy, rotating order, no human wait, loopback model+MCP",
               samples=samples,summary={})
    for mode, values in samples.items():
        out["summary"][mode]=[
            dict(p50=statistics.median(v),p95=sorted(v)[math.ceil(.95*len(v))-1])
            for v in zip(*values)]
    print(json.dumps(out["summary"]))
    if os.getenv("CW_APPROVAL_RESULTS"):
        Path(os.environ["CW_APPROVAL_RESULTS"]).write_text(json.dumps(out,indent=2)+"\n",encoding="utf8")


if __name__ == "__main__":
    main()
