"""Disposable DB only. Password + API key represent one voter with different privileges."""
import os
import secrets
import uuid

from access_check import MEMBERS, profile, rotate, save, scope
from capability_check import fixture
from resilience_check import model
from smoke import request, TAG
from tool_approval_check import change, decide, message
from workspace_identity_check import DENY, enter, login, request as console

PROJECT = "line-a"
REVIEWER = "review-" + TAG


def publish(name, mode, ref):
    spec = dict(name="查单 " + mode, mode="AGENT", description="synthetic only", instructions="Use MCP09",
                modelRef=ref, historyTurns=0, topK=3, timeoutSeconds=20, tools=["lookup_ticket"],
                requiredTools=["lookup_ticket"], inputNames=["workOrderId"])
    path = "/admin/agents/" + name
    request(path + "/configured-draft", dict(expectedRevision=0, spec=spec, policy=change(0, mode)), "PUT")
    request(path + "/publish", dict(revision=1, expectedDeploymentVersion=0))


def main():
    initial, temporary, password = (secrets.token_hex(20) for _ in range(3))
    console("/identity/setup", body=dict(setupToken=os.environ["CW_SETUP_TOKEN"],
            username="lab-root", displayName="合成管理员", password=initial))
    root = login("lab-root", initial)

    def admin(kind, row, expected=(200,)):
        return console("/identity/admin/" + kind, root, row, expected)

    fixture("normal")
    ref = model("no-tool", tools=True)
    one, dual, other = ("desk-" + x + TAG for x in ("one", "dual", "other"))
    for name in (one, dual, other):
        publish(name, "DUAL" if name == dual else "SINGLE", ref)
    rights = scope([one, dual], objects=["lookup_ticket/WO-21"])
    path = MEMBERS + "/" + REVIEWER
    save(path, profile(rights, "ADMIN"))
    key = rotate(path)
    admin("account", dict(username=REVIEWER, displayName="复核组", password=temporary,
                          enabled=True, superAdmin=False, version=0))
    console("/identity/password", login(REVIEWER, temporary), dict(currentPassword=temporary, password=password))
    session = login(REVIEWER, password)
    role = dict(project=PROJECT, key="narrow", name="调用审批人", baseRole="REVIEWER",
                rights=rights, maxInFlight=1, version=0)
    for invalid in (scope([one]), scope(objects=["lookup_ticket/WO-21"]),
                    scope([one], objects=["lookup_ticket/customer:1"]), scope([one], objects=["current_date"])):
        admin("role", dict(role, rights=invalid), (400,))
    admin("role", role)
    grant = dict(project=PROJECT, username=REVIEWER, role="narrow", enabled=True, version=0)
    admin("grant", dict(grant, reviewMember=REVIEWER), DENY)
    admin("grant", grant)
    assert console("/identity/overview", session)["workspace"]["grants"][0]["requiresProof"]
    console("/identity/enter", session, dict(project=PROJECT), DENY)
    proof = dict(project=PROJECT, token=key, version=1)
    console("/identity/link-reviewer", session, dict(proof, token="cw8_m_" + "a" * 43), DENY)
    console("/identity/link-reviewer", session, proof)
    console("/identity/link-reviewer", session, proof, (409,))
    admin("grant", dict(grant, role="ADMIN", version=2), (409,))
    admin("role", dict(role, baseRole="ADMIN", version=1), (409,))
    reviewer = enter(session, PROJECT)
    for auth, expected in ((key, "ADMIN"), (reviewer, "REVIEWER")):
        me = request("/v1/me", token=auth)
        assert me["user"] == REVIEWER and me["role"] == expected
    for uri in ("/admin/agents", "/v1/agents", "/admin/workflow-reviews", "/admin/access/members"):
        console(uri, reviewer, expected=DENY)
    console("/v1/agents/" + one + "/runs", reviewer, message(), DENY)
    print("PASS proof required, invalid and reused proof rejected, scope validation and no elevation")

    def submit(agent, obj="WO-21"):
        idem = {"Idempotency-Key": uuid.uuid4().hex}
        ticket = request("/v1/agents/" + agent + "/tool-approvals", message(obj), **idem)
        return ticket, idem

    visible, headers = submit(one)
    wrong, _ = submit(other)
    outside, _ = submit(one, "WO-22")
    for query in ("", "?history=true"):
        assert [t["id"] for t in request("/admin/tool-approvals" + query, token=reviewer)] == [visible["id"]]
    decide(wrong, reviewer, status=403)
    decide(outside, reviewer, status=403)
    pair, _ = submit(dual)
    voted = decide(pair, reviewer)
    decide(voted, key, status=409)
    assert voted["approved"] == 1 and voted["status"] == "PENDING"
    print("PASS agent and object filtering before history limit, one subject cannot vote twice")

    assert decide(visible, reviewer)["status"] == "APPROVED"
    admin("grant", dict(grant, enabled=False, version=2))
    console("/v1/me", reviewer, expected=DENY)
    request("/v1/agents/" + one + "/runs", message(), status=403, **headers)
    assert fixture()["calls"] == 0
    assert request("/v1/me", token=key)["role"] == "ADMIN"
    print("PASS approval revocation before execution, zero MCP calls, independent key remains valid")


if __name__ == "__main__":
    main()
