"""Opt-in bootstrap for the existing loopback telecom lab only. No passwords or keys in output."""
import json
import os
from contextlib import contextmanager
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

ORIGIN = "http://127.0.0.1:8186"
PROJECT, AGENT = "line-a", "telco-line-desk"
REVIEWER = "line-reviewer"
OBJECTS = [f"telco_lookup_ticket/WO-2026-{n:03d}" for n in (1, 2, 3)]
DOCS = ["telco-line-guide/" + name for name in ("outage", "degraded", "restored")]
DEPARTMENTS = [
    ("enterprise", "政企客户部", None), ("service", "专线服务台", "enterprise"),
    ("network", "网络运行维护部", None), ("duty", "值班复核组", "network"),
]
MEMBERS = [
    ("line-seat", "林晓 · 专线坐席", "service", "SEAT"),
    (REVIEWER, "陈远 · 值班复核", "duty", "APPROVER"),
    ("line-trainee", "周宁 · 见习坐席", "service", "TRAINEE"),
]


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


http = build_opener(ProxyHandler({}), NoRedirect())


def api(path, token=None, body=None, expected=(200,)):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = json.dumps(body).encode() if body is not None else None
    try:
        with http.open(Request(ORIGIN + path, data, headers), timeout=15) as response:
            status, raw = response.status, response.read()
    except HTTPError as err:
        status, raw = err.code, b""
    if status not in expected:
        raise RuntimeError(f"{path} returned HTTP {status}")
    return json.loads(raw) if raw else {}


@contextmanager
def session(name, password):
    key = api("/identity/login", body=dict(username=name, password=password))["token"]
    try:
        yield key
    finally:
        api("/identity/logout", key, {})


def ensure(admin, kind, items, target, allowed_names=()):
    """Create missing rows. Stop on drift, including suspended users and changed grants."""
    ids = {"role": ("project", "key"), "account": ("username",), "grant": ("project", "username")}
    keys = ids.get(kind, ("key",))
    row = next((r for r in items if all(r[k] == target[k] for k in keys)), None)
    if row:
        for k, v in target.items():
            if k == "password" or row.get(k) == v:
                continue
            if k == "rights" and all(set(row[k][f]) == set(allowed) for f, allowed in v.items()):
                continue
            if k == "name" and row[k] in allowed_names:
                continue
            raise RuntimeError(f"Existing {kind} differs in {k}. Review in the console.")
        if row.get("name") == target.get("name"):
            return row
    api("/identity/admin/" + kind, admin, dict(target, version=row["version"] if row else 0))
    print("configured", kind, *(target[k] for k in keys))
    return None


def configure(admin, legacy):
    overview = api("/identity/overview", admin)
    w = overview["workspace"]
    # Do not rename a shared tenant or move existing user data.
    assert [p["key"] for p in w["projects"] if p["tenant"] == "legacy"] == [PROJECT]
    ensure(admin, "tenant", w["tenants"], dict(key="legacy", name="华东电信运营分公司", enabled=True), ("原有项目",))
    ensure(admin, "project", w["projects"],
           dict(key=PROJECT, tenant="legacy", name="政企专线保障中心", enabled=True), (PROJECT,))
    for key, name, parent in DEPARTMENTS:
        ensure(admin, "department", w["departments"], dict(key=key, name=name, parent=parent))
    for key, title, base, docs, limit in [
        ("line-operator", "专线坐席", "VIEWER", DOCS, 2),
        ("line-auditor", "专线独立审批人", "REVIEWER", [], 1),
    ]:
        ensure(admin, "role", w["roles"], dict(project=PROJECT, key=key, name=title, baseRole=base,
               rights=dict(agents=[AGENT], objects=OBJECTS, documents=docs), maxInFlight=limit))
    for name, display, dept, env in MEMBERS:
        temporary = os.environ["CW_" + env + "_TEMP"]
        password = os.environ["CW_" + env + "_PASSWORD"]
        row = ensure(admin, "account", overview["accounts"], dict(username=name, displayName=display,
                     department=dept, enabled=True, superAdmin=False, password=temporary))
        if not row or row["mustChangePassword"]:
            token = api("/identity/login", body=dict(username=name, password=temporary))["token"]
            api("/identity/password", token, dict(currentPassword=temporary, password=password))
        with session(name, password) as personal:
            if env == "TRAINEE":
                continue  # leave for the administrator exercise, preserve any later grant
            if env == "SEAT" and os.getenv("CW_ASSIGN_IN_UI") == "yes":
                continue
            role = "line-auditor" if env == "APPROVER" else "line-operator"
            ensure(admin, "grant", w["grants"], dict(project=PROJECT, username=name, role=role, enabled=True))
            if env == "APPROVER":
                own = api("/identity/overview", personal)["workspace"]
                binding = next(g for g in own["grants"] if g["project"] == PROJECT)
                if binding.get("requiresProof"):
                    api("/identity/link-reviewer", personal,
                        dict(project=PROJECT, version=binding["version"], token=legacy))
                else:
                    assert binding.get("reviewMember") == name
            ticket = api("/identity/enter", personal, dict(project=PROJECT))["token"]
            me = api("/v1/me", ticket)
            assert not me["admin"] and me["channel"] == "CONSOLE"
            api("/admin/agents", ticket, expected=(401, 403))
            if env == "APPROVER":
                assert me["user"] == name and me["role"] == "REVIEWER"
                api("/admin/tool-approvals", ticket)
                api("/v1/agents", ticket, expected=(401, 403))
            else:
                assert me["role"] == "VIEWER" and me["user"] == "u." + name
                api("/admin/tool-approvals", ticket, expected=(401, 403))
                assert [a["agentKey"] for a in api("/v1/agents", ticket)["items"]] == [AGENT]
            print("verified account", me["user"], me["role"])


def main():
    if not __debug__ or os.getenv("CW_TEST_URL") != ORIGIN or os.getenv("CW_LINE_LAB") != "synthetic":
        raise SystemExit("Requires the explicit synthetic loopback preview.")
    owner, legacy = os.environ["CW_ADMIN_TOKEN"], os.environ["CW_REVIEW_TOKEN"]
    me, peer = api("/v1/me", owner), api("/v1/me", legacy)
    assert (me["project"], me["role"], me["user"]) == (PROJECT, "OWNER", "maintainer")
    assert (peer["project"], peer["role"], peer["user"]) == (PROJECT, "ADMIN", REVIEWER)
    assert api("/admin/agents/" + AGENT + "/tool-policy", owner)["rules"] == [
        dict(tool="telco_lookup_ticket", mode="SINGLE")]
    with session("platform-admin", os.environ["CW_PLATFORM_PASSWORD"]) as admin:
        configure(admin, legacy)
    assert api("/v1/me", owner) == me and api("/v1/me", legacy) == peer
    print("PASS unchanged owner and reviewer credentials")


if __name__ == "__main__":
    main()
