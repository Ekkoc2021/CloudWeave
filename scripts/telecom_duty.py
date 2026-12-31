"""Add a relief reviewer and enable in-app routing for the synthetic telecom lab only."""
import os
import json
from urllib.request import Request

from telecom_accounts import ORIGIN, PROJECT, REVIEWER, AGENT, api, ensure, http, session


def configure():
    if not __debug__ or os.getenv("CW_LINE_LAB") != "synthetic" or os.getenv("CW_TEST_URL") != ORIGIN:
        raise SystemExit("Only the existing synthetic loopback preview is supported.")
    owner = os.environ["CW_ADMIN_TOKEN"]
    assert api("/v1/me", owner)["user"] == "maintainer"
    assert api("/v1/me", os.environ["CW_REVIEW_TOKEN"])["user"] == REVIEWER
    assert api("/admin/agents/" + AGENT + "/tool-policy", owner)["rules"] == [
        dict(tool="telco_lookup_ticket", mode="SINGLE")]
    assert not api("/v1/inbox/messages/deliveries", owner)["enabled"], "External delivery must be off"
    relief = "line-relief"
    with session("platform-admin", os.environ["CW_PLATFORM_PASSWORD"]) as admin:
        overview = api("/identity/overview", admin)
        w = overview["workspace"]
        assert {u["username"] for u in overview["accounts"]} >= {
            "platform-admin", "line-seat", REVIEWER, "line-trainee"}
        assert any(g["project"] == PROJECT and g["username"] == REVIEWER and g["enabled"]
                   and g.get("reviewMember") == REVIEWER and g["role"] == "line-auditor" for g in w["grants"])
        temporary = os.environ["CW_RELIEF_TEMP"]
        password = os.environ["CW_RELIEF_PASSWORD"]
        member = ensure(admin, "account", overview["accounts"], dict(username=relief, displayName="秦岚 · 接班复核",
                        enabled=True, superAdmin=False, password=temporary, department="duty"))
        if not member or member["mustChangePassword"]:
            token = api("/identity/login", body=dict(username=relief, password=temporary))["token"]
            api("/identity/password", token, dict(currentPassword=temporary, password=password))
        ensure(admin, "grant", w["grants"], dict(project=PROJECT, username=relief, role="line-auditor", enabled=True))
        with session(relief, password) as alternate:
            ticket = api("/identity/enter", alternate, dict(project=PROJECT))["token"]
            assert api("/v1/me", ticket)["role"] == "REVIEWER"
            api("/admin/agents", ticket, expected=(401, 403))
            api("/v1/inbox/messages", ticket)
        workspace = api("/identity/enter", admin, dict(project=PROJECT))["token"]
        policy = api("/admin/inbox/policy", workspace)
        if policy["version"] == 0:
            # Use a password-authenticated OWNER ticket. Preserve later user adjustments.
            settings = dict(policy, enabled=True, primary=REVIEWER, backup="platform-admin",
                            cooldownSeconds=30, maxReminders=3, warnSeconds=300, escalateSeconds=120,
                            handoverMinutes=15, mcpSlaMinutes=240)
            headers = {"Authorization": "Bearer " + workspace, "Content-Type": "application/json"}
            with http.open(Request(ORIGIN + "/admin/inbox/policy", json.dumps(settings).encode(),
                                   headers, method="PUT"), timeout=10) as result:
                assert json.load(result)["version"] == 1
        panel = api("/v1/inbox", workspace)
        print("Routing", panel["duty"]["primary"], panel["duty"]["backup"], "enabled", panel["duty"]["enabled"])
        assert {REVIEWER, relief, "platform-admin"} <= {c["username"] for c in panel["candidates"]}
        print("PASS relief login and scope, existing accounts preserved, local delivery only")


if __name__ == "__main__":
    configure()
