"""Synthetic loopback only. Run with a fresh PostgreSQL fixture and the existing MCP/model fixtures."""
import json
import math
import os
import secrets
import statistics
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import workflow_check as wf
from capability_check import DISCOVER, REG, fixture, proposal, review
from resilience_check import app, model
from reviewer_identity_check import publish
from smoke import ADMIN, OTHER, TAG, request
from tool_approval_check import change, decide, message
from workspace_identity_check import DENY, enter, login, request as console

PROJECT = "line-a"
ROOT = "/v1/inbox"
POLICY = "/admin/inbox/policy"
HANDOVER = ROOT + "/handover"
MESSAGES = ROOT + "/messages"
PEER = os.environ["CW_REVIEW_TOKEN"]


def wait_event(token, kind, ref, seconds=14):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        events = [e for e in request(MESSAGES, token=token)["items"] if e["ref"] == ref and e["kind"] == kind]
        if events:
            assert len(events) == 1
            return events[0]
        time.sleep(.55)
    raise AssertionError("missing " + kind)


def measure():
    cases = {
        "threeQueues": ["/admin/tool-approvals", "/admin/workflow-reviews", REG],
        "inbox": [ROOT],
        "unread": [MESSAGES + "?unreadOnly=true&limit=1"],
    }
    samples = {k: [] for k in cases}
    order = list(cases)
    for run in range(24):
        for name in order[run % 3:] + order[:run % 3]:
            start = time.perf_counter()
            for path in cases[name]:
                request(path, token=PEER)
            if run >= 3:
                samples[name].append(round((time.perf_counter() - start) * 1000, 2))
    stats = {k: dict(p50=statistics.median(v), p95=sorted(v)[math.ceil(.95 * len(v)) - 1])
             for k, v in samples.items()}
    print("latency ms", json.dumps(stats), flush=True)
    if os.getenv("CW_INBOX_METRICS"):
        Path(os.environ["CW_INBOX_METRICS"]).write_text(json.dumps(dict(
            units="ms", case="local HTTP, one sequential client, 3 warmups, 21 rotated samples per variant",
            paths=cases, summary=stats, samples=samples), indent=2) + "\n", encoding="utf8")


def main():
    password = secrets.token_hex(22)
    console("/identity/setup", body=dict(setupToken=os.environ["CW_SETUP_TOKEN"],
            username="duty-root", displayName="管理员", password=password))
    root = login("duty-root", password)
    fixture("normal")
    name = "notice-" + TAG
    ref_model = model("no-tool", tools=True)
    publish(name, "SINGLE", ref_model)
    request("/admin/agents/" + name + "/tool-policy", dict(change(1, "SINGLE"), ttlSeconds=60), "PUT")

    def admin(resource, record):
        return console("/identity/admin/" + resource, root, record)

    def member(user):
        temp, new = secrets.token_hex(23), secrets.token_hex(24)
        admin("account", dict(username=user, displayName=user, enabled=True, superAdmin=False,
                              password=temp, version=0))
        admin("grant", dict(project=PROJECT, username=user, enabled=True, role="watch", version=0))
        console("/identity/password", login(user, temp), dict(currentPassword=temp, password=new))
        return enter(login(user, new), PROJECT)

    admin("role", dict(project=PROJECT, key="watch", name="值班", baseRole="REVIEWER", maxInFlight=1,
                       rights=dict(agents=[name], documents=[], objects=["lookup_ticket/WO-21"]), version=0))
    first, second = member("duty-a"), member("duty-b")
    policy = request(POLICY)
    assert not policy["enabled"] and policy["version"] == 0
    console(POLICY, first, expected=DENY)
    wanted = dict(policy, enabled=True, primary="duty-a", backup="duty-b", cooldownSeconds=5, maxReminders=2,
                  warnSeconds=53, escalateSeconds=48, handoverMinutes=1)
    request(POLICY, dict(wanted, backup="duty-a"), "PUT", status=400)
    request(POLICY, dict(wanted, backup="absent"), "PUT", status=409)
    configured = request(POLICY, wanted, "PUT")
    request(POLICY, wanted, "PUT", status=409)
    assert configured["version"] == 1 and request(ROOT, token=first)["duty"]["canOffer"]

    def submit(obj="WO-21"):
        ticket = request("/v1/agents/" + name + "/tool-approvals", message(obj),
                         **{"Idempotency-Key": uuid.uuid4().hex})
        return ticket, "TOOL:" + ticket["id"]

    def items(token):
        return {i["ref"]: i for i in request(ROOT, token=token)["items"]}

    started = time.monotonic()
    ticket, ref = submit()
    assert items(ADMIN)[ref]["mine"] and items(first)[ref]["actionable"] and not items(OTHER)
    wait_event(first, "NEW", ref)
    assert not request(MESSAGES, token=second)["unread"]
    console(ROOT + "/remind", OTHER, dict(ref=ref), (404,))

    def race(_):
        try:
            request(ROOT + "/remind", dict(ref=ref))
            return 200
        except AssertionError as err:
            return err.args[0][1]

    with ThreadPoolExecutor(8) as pool:
        codes = sorted(pool.map(race, range(8)))
    assert codes == [200] + [429] * 7, codes
    assert items(ADMIN)[ref]["reminders"] == 1
    event = wait_event(first, "REMINDER", ref)
    assert request(MESSAGES + "/" + str(event["id"]) + "/read", {}, token=first)["updated"] == 1
    assert request(MESSAGES, token=first)["unread"] >= 1
    wait_event(first, "DUE_SOON", ref)
    wait_event(second, "ESCALATED", ref)
    request(ROOT + "/remind", dict(ref=ref))
    request(ROOT + "/remind", dict(ref=ref), status=409)
    wait_event(second, "REMINDER", ref)
    print("PASS requester isolation, 8 concurrent reminders, cap, warning, escalation", flush=True)

    other, other_ref = submit("WO-22")
    assert other_ref not in items(first)
    wait_event(ADMIN, "UNASSIGNED", other_ref)
    assert all(e["ref"] != other_ref for e in request(MESSAGES, token=first)["items"])
    decide(other, PEER, "REJECT")
    wait_event(ADMIN, "REJECTED", other_ref)
    reg = request(REG, proposal(request(DISCOVER + "?limit=50")["items"][0]["remote"]))
    alias = reg["alias"]
    flow_agent = app("notice-flow", ref_model, None)
    flow = wf.publish("desk", [wf.call("first", flow_agent, next="check"),
                      wf.node("check", "APPROVAL", review="OWNER", text="复核")])
    fid = wf.start(flow)["id"]
    row = wf.wait(fid, "APPROVAL")["execution"]
    ids = {"FLOW:" + fid, "MCP:" + alias, ref}
    assert ids.issubset(items(PEER)) and ids.issubset(items(ADMIN))
    assert not (ids - {ref}).intersection(items(first))
    measure()
    wf.decision(row, "REJECT", "synthetic", token=PEER)
    review(alias, "REJECTED", token=PEER)
    wait_event(ADMIN, "REJECTED", "MCP:" + alias)
    wait_event(ADMIN, "REJECTED", "FLOW:" + fid)
    print("PASS three queues, requester results and limited scope", flush=True)

    def hand(action, actor, version, status=200, target=None):
        return request(HANDOVER, dict(action=action, version=version, target=target, reason="合成值班交接"),
                       token=actor, status=status)

    hand("OFFER", first, 1, target="duty-b")
    hand("ACCEPT", first, 2, 403)
    hand("DECLINE", second, 2)
    hand("OFFER", first, 3, target="duty-b")
    hand("CANCEL", first, 4)
    hand("OFFER", first, 5, target="duty-b")
    hand("ACCEPT", second, 6)
    hand("ACCEPT", second, 6, 409)
    assert request(POLICY)["primary"] == "duty-b"
    another, next_ref = submit()
    wait_event(second, "NEW", next_ref)
    decide(another, second)
    wait_event(ADMIN, "APPROVED", next_ref)
    request(ROOT + "/remind", dict(ref=next_ref), status=409)
    print("PASS reject, cancel, accept, stale handover, route to incoming shift, no post-approval reminder", flush=True)

    impact = admin("offboarding/preview", dict(username="duty-b"))
    assert PROJECT in impact["dutyProjects"]
    confirm = {k: impact[k] for k in ("username", "version", "snapshot")}
    admin("offboarding/execute", dict(confirm, confirm="duty-b", reason="合成离职演练"))
    console("/v1/me", second, expected=DENY)
    assert request(POLICY)["primary"] == "duty-a" and request(POLICY).get("backup") is None
    assert request("/admin/inbox/history")[0]["action"] == "OFFBOARD"
    print("PASS retirement promotes available backup", flush=True)
    if os.getenv("CW_INBOX_EXPIRE") == "yes":
        wait_event(ADMIN, "EXPIRED", ref, 74)
        wait_event(first, "TIMEOUT_ESCALATED", ref)
        assert items(ADMIN)[ref]["state"] == "EXPIRED"
        decide(ticket, first, status=409)
        assert fixture()["calls"] == 0
        print("PASS hard expiry denied", round(time.monotonic() - started, 1), "seconds, zero MCP", flush=True)
    if os.getenv("CW_INBOX_TIMERS") == "yes":
        third = member("duty-c")
        restored = request(POLICY, dict(request(POLICY), backup="duty-root", mcpSlaMinutes=1,
                                       warnSeconds=40, escalateSeconds=20), "PUT")
        old = admin("offboarding/preview", dict(username="duty-a"))
        hand("OFFER", first, restored["version"], target="duty-c")
        body = dict(username="duty-a", confirm="duty-a", snapshot=old["snapshot"],
                    version=old["version"], reason="模拟版本冲突")
        console("/identity/admin/offboarding/execute", root, body, (409,))
        assert items(first) is not None
        owner = enter(root, PROJECT)
        used = {r["alias"] for r in request(REG)}
        name = next(x["remote"] for x in request(DISCOVER + "?limit=50")["items"]
                    if "desk_" + x["remote"] not in used)
        reg = request(REG, proposal(name))
        current = "MCP:" + reg["alias"]
        wait_event(owner, "NEW", current)
        wait_event(owner, "DUE_SOON", current, 30)
        wait_event(owner, "ESCALATED", current, 30)
        wait_event(ADMIN, "SLA_BREACH", current, 32)
        wait_event(owner, "TIMEOUT_ESCALATED", current)
        assert items(owner)[current]["actionable"]
        review(reg["alias"], "REJECTED", token=PEER)
        hand("ACCEPT", third, restored["version"]+1, 409)
        assert request(POLICY)["primary"] == "duty-a"
        assert any(row["action"]=="TIMEOUT" for row in request("/admin/inbox/history"))
        assert fixture()["calls"] == 0
        print("PASS stale retirement preview, 60s shift timeout retained duty, MCP SLA requires manual decision")



if __name__ == "__main__":
    main()
