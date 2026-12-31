"""Run the synthetic line-c journey against an empty, disposable local CloudWeave database."""

import argparse
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.request import Request
import uuid

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1]))
import telecom_accounts as accounts
from telecom_preview import AGENT, DOCUMENTS, KB, SAMPLE, TOOL

PROJECT = "line-c"
ADMIN = "platform-admin"
REVIEWER = "line-reviewer"
MEMBER = "/admin/access/members/" + REVIEWER
AGENT_PATH = "/v1/agents/" + AGENT
APPROVAL = AGENT_PATH + "/tool-approvals"
RUN = AGENT_PATH + "/runs"
POLICY = "/admin/inbox/policy"
INBOX = "/v1/inbox"
MESSAGES = INBOX + "/messages"
DENY = (401, 403)


def require_lab():
    origin = os.environ.get("CW_TEST_URL", "")
    if (not __debug__ or not re.fullmatch(r"http://127\.0\.0\.1:[1-9]\d{0,4}", origin)
            or os.getenv("CW_SOAK") != "isolated" or os.getenv("CW_LINE_LAB") != "synthetic"):
        raise SystemExit("Requires isolated synthetic loopback fixture and assertions enabled.")
    accounts.ORIGIN = origin
    owner = os.environ["CW_ADMIN_TOKEN"]
    me = accounts.api("/v1/me", owner)
    assert me["project"] == PROJECT and me["role"] == "OWNER"
    assert not accounts.api(MESSAGES + "/deliveries", owner)["enabled"]
    with accounts.http.open("http://127.0.0.1:58982/health", timeout=5) as r:
        assert json.load(r)["service"] == "synthetic-line"
    providers = {p["alias"]: p for p in accounts.api("/admin/models/providers", owner)}
    for alias, model in [("telchat", "ticket-lab"), ("telvec", "ticket-vector")]:
        assert providers[alias]["configured"] and providers[alias]["allowedModels"] == [model]
    return owner


def request(path, actor, body=None, status=200, idem=None, method=None):
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + actor}
    if idem:
        headers["Idempotency-Key"] = idem
    req = Request(accounts.ORIGIN + path, data, headers, method=method)
    try:
        response = accounts.http.open(req, timeout=40)
    except HTTPError as ex:
        response = ex
    with response:
        if response.status != status:
            raise AssertionError(f"{path} returned {response.status}, expected {status}")
        raw = response.read()
        return json.loads(raw) if raw else None


def bootstrap(owner, credentials):
    api = accounts.api
    status = api("/identity/status")
    assert status["setupEnabled"] and not status["initialized"], "Use an empty lab database"
    assert not api("/admin/models", owner) and not api("/admin/agents", owner)
    body = dict(setupToken=os.environ["CW_SETUP_TOKEN"], username=ADMIN,
                password=credentials["CW_PLATFORM_PASSWORD"], displayName="验收管理员")
    api("/identity/setup", body={**body, "setupToken": secrets.token_hex(36)}, expected=DENY)
    api("/identity/setup", body={**body, "password": "bad"}, expected=(400,))
    api("/identity/setup", body=body)
    api("/identity/setup", body=body, expected=(409,))
    with accounts.session(ADMIN, credentials["CW_PLATFORM_PASSWORD"]) as root:
        assert api("/identity/overview", root)["me"]["superAdmin"]
        api("/v1/me", root, expected=DENY)
    print("PASS setup rejects wrong token, weak password, replay and console token misuse")


def resources(owner):
    for alias, model, key, kind in [("telchat", "ticket-lab", "line-chat", "CHAT"),
                                    ("telvec", "ticket-vector", "line-embed", "EMBEDDING")]:
        cfg = dict(name="专线演练 · 本机合成 " + kind, kind=kind, provider=alias, model=model,
                   tools=kind == "CHAT", streaming=False, maxTokens=2048 if kind == "CHAT" else None)
        request("/admin/models/" + key, owner, dict(expectedRevision=0, config=cfg, enabled=True), method="PUT")
    for key, (title, text) in DOCUMENTS.items():
        request(f"/admin/knowledge-bases/{KB}/documents/{key}", owner,
                dict(title=title, text=text, embeddingRef="line-embed@1"), method="PUT")
    for query, key in [("专线全阻首次通报时限", "outage"), ("主链路丢包备路已承载", "degraded"),
                       ("恢复观察需要客户确认吗", "restored")]:
        page = request(f"/v1/knowledge-bases/{KB}/search", owner, dict(query=query, topK=3))
        assert page["items"][0]["documentKey"] == key
    print("PASS real storage and search with three synthetic concept vectors, expected top-1")


def enroll(owner):
    profile = dict(role="ADMIN", channel="KEY", enabled=True, delegable=False, maxInFlight=1,
                   rights=dict(agents=[], documents=[], objects=[]))
    request(MEMBER, owner, dict(expectedVersion=0, profile=profile), method="PUT")
    reviewer = request(MEMBER + "/rotate", owner, dict(expectedVersion=1, days=1))["token"]
    path = "/admin/mcp/registrations"
    config = dict(server="telco", remote="lookup_ticket", purpose="只读查询合成专线工单的状态、影响范围和处置进展",
                  exclusion="写操作、派单、退费或修改工单", example="WO-2026-001", maxChars=1200, reconnect=True)
    row = request(path, reviewer, config)
    assert row["config"] == config and row["submittedBy"] == REVIEWER and row["parameter"] == "workOrderId"
    decision = path + "/" + TOOL + "/decision"
    body = dict(status="APPROVED", reason="仅允许本机合成专线工单查证")
    accounts.api(decision, reviewer, body, (403, 409))
    request(decision, owner, body)
    assert TOOL in accounts.api("/admin/tools", owner)
    print("PASS independent MCP registration and approval")
    return reviewer


def link(owner, session, version, legacy):
    api = accounts.api
    path = "/identity/link-reviewer"
    proof = dict(project=PROJECT, version=version, token=legacy)
    api(path, session, proof, expected=(409,))
    member = next(m for m in api("/admin/access/members", owner) if m["member"] == REVIEWER)
    member["profile"]["rights"].update(agents=[AGENT], objects=accounts.OBJECTS)
    saved = request(MEMBER, owner, dict(expectedVersion=member["version"], profile=member["profile"]), method="PUT")
    token = request(MEMBER + "/rotate", owner, dict(expectedVersion=saved["version"], days=1))["token"]
    api("/v1/me", legacy, expected=DENY)
    proof["token"] = token
    api(path, session, proof)
    api(path, session, proof, expected=(409,))
    print("PASS missing object scope rejected, key rotation and proof, replay denied")
    return token


def team(owner, credentials, legacy):
    api, ensure = accounts.api, accounts.ensure
    with accounts.session(ADMIN, credentials["CW_PLATFORM_PASSWORD"]) as root:
        overview = api("/identity/overview", root)
        w = overview["workspace"]
        for key, name, parent in accounts.DEPARTMENTS:
            ensure(root, "department", w["departments"], dict(key=key, name=name, parent=parent))
        for key, name, role, docs, limit in [("line-operator", "专线坐席", "VIEWER", accounts.DOCS, 2),
                                              ("line-auditor", "专线独立审批人", "REVIEWER", [], 1)]:
            rights = dict(agents=[AGENT], objects=accounts.OBJECTS, documents=docs)
            ensure(root, "role", w["roles"], dict(project=PROJECT, key=key, name=name, baseRole=role,
                                                   rights=rights, maxInFlight=limit))
        members = accounts.MEMBERS + [("line-relief", "秦岚 · 接班复核", "duty", "RELIEF")]
        for name, display, dept, kind in members:
            temporary = secrets.token_hex(20)
            password = credentials[f"CW_{kind}_PASSWORD"]
            ensure(root, "account", overview["accounts"], dict(username=name, displayName=display,
                   department=dept, enabled=True, superAdmin=False, password=temporary))
            token = api("/identity/login", body=dict(username=name, password=temporary))["token"]
            api("/identity/overview", token, expected=DENY)
            api("/identity/password", token, dict(currentPassword=temporary, password=password))
            api("/identity/overview", token, expected=DENY)
            if kind in ("SEAT", "TRAINEE"):
                continue
            ensure(root, "grant", w["grants"], dict(project=PROJECT, username=name, role="line-auditor", enabled=True))
            with accounts.session(name, password) as personal:
                if kind == "APPROVER":
                    grants = api("/identity/overview", personal)["workspace"]["grants"]
                    grant = next(g for g in grants if g["project"] == PROJECT)
                    assert grant["requiresProof"]
                    legacy = link(owner, personal, grant["version"], legacy)
                ticket = api("/identity/enter", personal, dict(project=PROJECT))["token"]
                me = api("/v1/me", ticket)
                assert me["role"] == "REVIEWER" and not me["admin"] and me["channel"] == "CONSOLE"
                api("/admin/tool-approvals", ticket)
                api("/admin/agents", ticket, expected=DENY)
                api("/v1/agents", ticket, expected=DENY)
    return legacy


def browser(credentials, mode):
    # No setup secret, MCP credential or unrelated service secret in the browser process.
    keep = {"CW_ADMIN_TOKEN", "CW_TEST_URL", "CW_SOAK", "CW_LINE_LAB", "CW_CHROME", "CW_UI_SHOTS"}
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("CW_") or k in keep}
    roles = {"guide": (), "grant": ("PLATFORM", "SEAT", "TRAINEE")}.get(mode, ("SEAT", "APPROVER"))
    for role in roles:
        name = f"CW_{role}_PASSWORD"
        env[name] = credentials[name]
    result = subprocess.run(["node", str(HERE / "journey.cjs"), mode], check=True, env=env,
                            timeout=160, stdout=subprocess.PIPE)
    lines = result.stdout.decode("utf-8", errors="replace").splitlines()
    if not lines or lines[-1] != "CW_JOURNEY_COMPLETE " + mode:
        raise RuntimeError(f"Browser exited without completing {mode}")
    if mode == "guide":
        if not any(line.startswith("PASS public release 1 ") for line in lines):
            raise AssertionError("Guide did not verify publication")
    elif mode == "grant":
        if not any(line.startswith("PASS initially unassigned") for line in lines):
            raise AssertionError("Grant did not verify the initial roles")
    else:
        receipts = [json.loads(line[5:]) for line in lines if line.startswith("PASS {")]
        if len(receipts) != 1 or receipts[0].get("id") != mode or not all(
                receipts[0].get(field) for field in ("approval", "runId", "receipt")):
            raise AssertionError("Incomplete browser approval receipt")
    for line in lines:
        print(line, flush=True)


def calls():
    with accounts.http.open("http://127.0.0.1:58982/health", timeout=5) as r:
        return json.load(r)["calls"]


def vote(ticket, actor, action="APPROVE", status=200):
    return request("/admin/tool-approvals/" + ticket["id"] + "/decisions", actor,
                   dict(expectedVersion=ticket["version"], action=action, reason="本机合成审批"), status)


def rule(owner, mode, ttl):
    path = "/admin/agents/" + AGENT + "/tool-policy"
    current = request(path, owner)
    request(path, owner, dict(expectedRevision=current["revision"], ttlSeconds=ttl,
                              rules=[dict(tool=TOOL, mode=mode)]), method="PUT")


def question(key="WO-2026-001"):
    return dict(message=SAMPLE, inputs=dict(workOrderId=key))


def wait_event(ticket, actor, kind, seconds=20):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        items = request(MESSAGES, actor)["items"]
        matches = [r for r in items if r["ref"] == "TOOL:" + ticket["id"] and r["kind"] == kind]
        if matches:
            assert len(matches) == 1
            return matches[0]
        time.sleep(1)
    raise AssertionError("Missing notice " + kind)


def duty(owner, root, seat, reviewer, relief):
    before = calls()
    current = request(POLICY, owner)
    wanted = dict(current, enabled=True, primary=REVIEWER, backup="line-relief", cooldownSeconds=5,
                  maxReminders=2, warnSeconds=53, escalateSeconds=48, handoverMinutes=1)
    request(POLICY, owner, dict(wanted, backup=REVIEWER), 400, method="PUT")
    request(POLICY, owner, dict(wanted, backup="missing"), 409, method="PUT")
    version = request(POLICY, owner, wanted, method="PUT")["version"]
    request(POLICY, owner, wanted, 409, method="PUT")
    assert request(INBOX, reviewer)["duty"]["canOffer"]

    rule(owner, "SINGLE", 60)
    start = time.monotonic()
    idem = uuid.uuid4().hex
    ticket = request(APPROVAL, seat, question(), idem=idem)
    ref = "TOOL:" + ticket["id"]

    def item(actor):
        return next(r for r in request(INBOX, actor)["items"] if r["ref"] == ref)

    assert item(seat)["mine"] and item(reviewer)["actionable"]
    wait_event(ticket, reviewer, "NEW")
    request(INBOX + "/remind", seat, dict(ref=ref))
    request(INBOX + "/remind", seat, dict(ref=ref), 429)
    reminder = wait_event(ticket, reviewer, "REMINDER")
    assert request(MESSAGES + "/" + str(reminder["id"]) + "/read", reviewer, {})["updated"] == 1
    assert item(seat)["reminders"] == 1
    wait_event(ticket, reviewer, "DUE_SOON")
    wait_event(ticket, relief, "ESCALATED")
    request(INBOX + "/remind", seat, dict(ref=ref))
    request(INBOX + "/remind", seat, dict(ref=ref), 409)
    wait_event(ticket, relief, "REMINDER")
    print("PASS routing policy, inbox, receipt, cooldown, limit, deadline warning and escalation")

    def hand(action, actor, step, status=200):
        payload = dict(action=action, version=version + step, reason="本机合成交接")
        if action == "OFFER":
            payload["target"] = "line-relief"
        return request(INBOX + "/handover", actor, payload, status)

    hand("OFFER", reviewer, 0)
    hand("ACCEPT", reviewer, 1, 403)
    hand("DECLINE", relief, 1)
    hand("OFFER", reviewer, 2)
    hand("CANCEL", reviewer, 3)
    hand("OFFER", reviewer, 4)
    hand("ACCEPT", relief, 5)
    hand("ACCEPT", relief, 5, 409)
    assert request(POLICY, owner)["primary"] == "line-relief"
    reject_id = uuid.uuid4().hex
    reject = request(APPROVAL, seat, question(), idem=reject_id)
    wait_event(reject, relief, "NEW")
    vote(reject, relief, "REJECT")
    wait_event(reject, seat, "REJECTED")
    request(RUN, seat, question(), 409, reject_id)
    print("PASS declined, cancelled and accepted handovers, stale action blocked, new shift and rejection")

    wait_event(ticket, seat, "EXPIRED", 70)
    assert item(seat)["state"] == "EXPIRED"
    vote(ticket, reviewer, status=409)
    request(RUN, seat, question(), 409, idem)
    assert calls() == before
    print("PASS timeout enforcement", round(time.monotonic() - start, 1), "seconds, 0 MCP")
    impact = request("/identity/admin/offboarding/preview", root, dict(username="line-relief"))
    assert set(impact["dutyProjects"]) == {PROJECT}
    job = {k: impact[k] for k in ("username", "version", "snapshot")}
    job.update(confirm="line-relief", reason="合成替班账号离职")
    execute = "/identity/admin/offboarding/execute"
    request(execute, root, dict(job, confirm="other"), 400)
    request(execute, root, job)
    request(execute, root, job, 409)
    accounts.api("/v1/me", relief, expected=DENY)
    config = request(POLICY, owner)
    assert config["primary"] == REVIEWER and not config.get("backup")
    assert request("/admin/inbox/history", owner)[0]["action"] == "OFFBOARD"
    rule(owner, "SINGLE", 900)


def boundaries(owner, root, seat, reviewer, legacy):
    before = calls()
    original = request("/v1/me", legacy)
    assert original["role"] == "ADMIN" and original["user"] == REVIEWER
    request(APPROVAL, seat, question("WO-2026-999"), 403, uuid.uuid4().hex)
    accounts.api("/admin/tool-approvals", seat, expected=DENY)
    request(RUN, reviewer, question(), 403, uuid.uuid4().hex)
    rule(owner, "DUAL", 900)
    idem = uuid.uuid4().hex
    assert request(RUN, seat, question(), 409, idem)["code"] == "TOOL_APPROVAL_REQUIRED"
    ticket = request(APPROVAL, seat, question(), idem=idem)
    assert ticket["required"] == 2
    assert request(APPROVAL, seat, question(), idem=idem)["id"] == ticket["id"]
    request(APPROVAL, seat, question("WO-2026-002"), 409, idem)
    request(RUN, seat, question(), 409, idem)
    vote(ticket, seat, status=403)
    voted = vote(ticket, reviewer)
    assert voted["status"] == "PENDING" and voted["approved"] == 1
    vote(voted, legacy, status=409)
    request(RUN, seat, question(), 409, idem)
    assert vote(voted, owner)["status"] == "APPROVED"
    vote(voted, owner, status=409)
    request(RUN, seat, question("WO-2026-002"), 409, idem)
    assert calls() == before
    print("PASS scope, no self-approval, dual, no double vote across credentials, changed object denied")

    run_id = request(RUN, seat, question(), 202, idem)["runId"]
    assert request(RUN, seat, question(), 202, idem)["runId"] == run_id
    until = time.monotonic() + 30
    while time.monotonic() < until:
        data = request("/v1/runs/" + run_id, seat)
        if data["status"] in ("completed", "failed", "cancelled"):
            break
        time.sleep(.3)
    assert data["status"] == "completed" and "WO-2026-001" in data["answer"]
    assert request(RUN, seat, question(), 202, idem)["runId"] == run_id
    assert calls() - before == 1
    print("PASS original + immediate retry + completed replay => 1 run, 1 MCP", run_id)

    rule(owner, "SINGLE", 900)
    key = uuid.uuid4().hex
    vote(request(APPROVAL, seat, question(), idem=key), reviewer)
    grants = request("/identity/overview", root)["workspace"]["grants"]
    target = next(g for g in grants if g["project"] == PROJECT and g["username"] == REVIEWER)
    grant = dict(project=PROJECT, username=REVIEWER, role="line-auditor", version=target["version"], enabled=False)
    request("/identity/admin/grant", root, grant)
    try:
        accounts.api("/v1/me", reviewer, expected=DENY)
        request(RUN, seat, question(), 403, key)
        assert request("/v1/me", legacy) == original
        assert calls() - before == 1
    finally:
        request("/identity/admin/grant", root, dict(grant, version=grant["version"] + 1, enabled=True))
    print("PASS revoked reviewer cannot authorize execution, independent API key still valid")


def lifecycle(credentials, legacy):
    def enter(session):
        return request("/identity/enter", session, dict(project=PROJECT))["token"]

    with (accounts.session(ADMIN, credentials["CW_PLATFORM_PASSWORD"]) as root,
          accounts.session("line-seat", credentials["CW_SEAT_PASSWORD"]) as staff,
          accounts.session(REVIEWER, credentials["CW_APPROVER_PASSWORD"]) as first):
        relief_login = dict(username="line-relief", password=credentials["CW_RELIEF_PASSWORD"])
        relief = accounts.api("/identity/login", body=relief_login)["token"]
        request("/identity/enter", staff, dict(project="line-b"), 403)
        owner, seat, reviewer = enter(root), enter(staff), enter(first)
        duty(owner, root, seat, reviewer, enter(relief))
        accounts.api("/identity/overview", relief, expected=DENY)
        accounts.api("/identity/login", body=relief_login, expected=DENY)
        print("PASS synthetic relief offboarding, login/session/project revoked and backup promoted")
        boundaries(owner, root, seat, reviewer, legacy)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["fresh", "replay"])
    mode = parser.parse_args().mode
    owner = require_lab()
    credentials = {}
    if mode == "fresh":
        for role in ("PLATFORM", "SEAT", "APPROVER", "TRAINEE", "RELIEF"):
            credentials[f"CW_{role}_PASSWORD"] = secrets.token_hex(22)
        bootstrap(owner, credentials)
        resources(owner)
        legacy = enroll(owner)
        browser(credentials, "guide")
        legacy = team(owner, credentials, legacy)
        browser(credentials, "grant")
    else:
        credentials = {name: os.environ[name] for name in ["CW_SEAT_PASSWORD", "CW_APPROVER_PASSWORD"]}
    for key in ("WO-2026-001", "WO-2026-002", "WO-2026-003"):
        browser(credentials, key)
    if mode == "fresh":
        lifecycle(credentials, legacy)


if __name__ == "__main__":
    main()
