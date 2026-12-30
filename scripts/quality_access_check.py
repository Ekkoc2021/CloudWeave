"""Synthetic loopback only. Add --joint on a fresh intelligence_lab deployment."""
import argparse
import json
import os
import re

from access_check import MEMBERS, OTHER, TAG, VIEWER, profile, request, rotate, save, scope, start
from capability_check import REG, fixture, observed, proposal, review
from resilience_check import app, model
from smoke import BASE

SUBJECTS = "/admin/quality/subjects"


def subject(name):
    row = next(item for item in request(SUBJECTS) if item["member"] == name)
    assert set(row) == {"member", "version", "role", "channel", "credential"}
    return row


def main(joint):
    if not (__debug__ and os.getenv("CW_SOAK") == "isolated"
            and re.fullmatch(r"http://127\.0\.0\.1:[1-9][0-9]{0,4}", BASE)):
        raise SystemExit("Requires CW_SOAK=isolated and a private loopback deployment")
    fixture("normal")
    tool = "lookup_ticket"
    inputs = {"workOrderId": "WO-21"}
    if joint:
        tool = "combo_lookup_bundle"
        inputs.update(page="2", filter='{"regions":["west"]}')
        if tool not in request("/admin/tools"):
            maker = MEMBERS + "/quality-maker-" + TAG
            save(maker, profile(scope(), "ADMIN"))
            request(REG, proposal("lookup_bundle", server="combo"), token=rotate(maker))
            review(tool, "APPROVED")
    ref = model("no-tool", tools=True)
    key = app("quality-access", ref, None, mode="AGENT", tools=[tool],
              requiredTools=[tool], inputNames=list(inputs))
    path = "/admin/agents/" + key
    preview = path + "/access-preview"
    member = "quality-reader-" + TAG
    mpath = MEMBERS + "/" + member
    grants = [tool + "/WO-21"] + ([tool + "/region:west"] if joint else [])
    rights = scope([key], objects=grants)
    save(mpath, profile(rights))
    row = subject(member)
    assert row["credential"] == "NO_KEY"
    sample = dict(member=member, expectedMemberVersion=row["version"], expectedRevision=1,
                  message="QA_SYNTHETIC_66", inputs=inputs)
    assert request(preview, sample)["verdict"] == "DENY"
    caller = rotate(mpath)
    request(preview, sample, status=409)
    sample["expectedMemberVersion"] = subject(member)["version"]
    for token in [VIEWER, caller]:
        request(SUBJECTS, token=token, status=403)
        request(preview, sample, token=token, status=403)
    request(preview, sample, token=OTHER, status=404)
    request(preview, dict(sample, expectedRevision=2), status=409)
    assert request(preview, dict(sample, inputs=dict(inputs, extra="bad")))["verdict"] == "DENY"
    before = (fixture()["calls"], len(observed()), request("/admin/tool-approvals"))
    allowed = request(preview, sample)
    assert allowed["verdict"] == "ALLOW" and allowed["apiOutput"]["reasoning"] == "OFF"
    assert all(v not in json.dumps(allowed) for v in [sample["message"], "WO-21", caller])
    for replacement, code in [({}, "OBJECT_INPUT"), (dict(inputs, workOrderId="WO-22"), "OBJECT_DENIED")]:
        denied = request(preview, dict(sample, inputs=replacement))
        assert denied["verdict"] == "DENY" and code in {c["code"] for c in denied["checks"]}
    if joint:
        east = dict(inputs, filter='{"regions":["west","east"]}')
        denied = request(preview, dict(sample, inputs=east))
        assert denied["verdict"] == "DENY"
        assert any(c["code"] == "JOINT_DENIED" and "/filter/regions/*" in c["resource"]
                   for c in denied["checks"])
        start(caller, key, inputs=east, status=403)
        print("PASS nested region preview and actual deny agree")
    for revision, mode in enumerate(["SINGLE", "DUAL", "DENY"]):
        policy = dict(expectedRevision=revision, ttlSeconds=300, rules=[dict(tool=tool, mode=mode)])
        request(path + "/tool-policy", policy, "PUT")
        result = request(preview, sample)
        if mode == "DENY":
            assert result["verdict"] == "DENY"
        else:
            assert result["verdict"] == "REVIEW" and result["reviewers"] == revision + 1
            assert result["ownerRequired"] == (joint or mode == "DUAL")
            assert result["approvalSeconds"] <= 300
            blocked = start(caller, key, inputs=inputs, status=409)
            assert blocked["code"] == "TOOL_APPROVAL_REQUIRED"
    assert before == (fixture()["calls"], len(observed()), request("/admin/tool-approvals"))
    save(mpath, profile(rights, enabled=False), subject(member)["version"])
    request(preview, sample, status=409)
    disabled = request(preview, dict(sample, expectedMemberVersion=subject(member)["version"]))
    assert any(c["code"] == "DISABLED" for c in disabled["checks"])
    print("PASS owner, project fence, credential epoch, exact object, approval quorum and zero calls")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--joint", action="store_true")
    main(parser.parse_args().joint)
