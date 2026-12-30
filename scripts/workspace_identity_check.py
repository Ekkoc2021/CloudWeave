"""Isolated fresh DB only. Real HTTP, no model requests or credential output."""
import json
import os
import secrets
from urllib.error import HTTPError
from urllib.request import Request, build_opener, HTTPRedirectHandler, ProxyHandler

BASE = os.environ.get("CW_TEST_URL")
if not __debug__ or BASE != "http://127.0.0.1:18357" or os.getenv("CW_SOAK") != "isolated":
    raise SystemExit("An isolated empty fixture on the pinned loopback port is required.")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


http = build_opener(ProxyHandler({}), NoRedirect())
DENY = (401, 403)


def request(path, token=None, body=None, expected=(200,)):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    payload = json.dumps(body).encode() if body is not None else None
    try:
        with http.open(Request(BASE + path, data=payload, headers=headers), timeout=10) as r:
            status, result = r.status, r.read()
    except HTTPError as e:
        status, result = e.code, b""
    if status not in expected:
        raise AssertionError(f"{path}: HTTP {status}, expected {expected}")
    return json.loads(result) if result else {}


def login(username, password):
    return request("/identity/login", body=dict(username=username, password=password))["token"]


def enter(session, project):
    return request("/identity/enter", session, dict(project=project))["token"]


def main():
    original = os.environ["CW_ADMIN_TOKEN"]
    before = request("/v1/me", original)
    assert before["project"] == "line-a" and before["role"] == "OWNER"
    initial, temporary, changed = (secrets.token_hex(20) for _ in range(3))
    root = "workspace-root"
    name = "workspace-user"
    request("/identity/setup", body=dict(setupToken=os.environ["CW_SETUP_TOKEN"],
            username=root, displayName="验收管理员", password=initial))
    admin = login(root, initial)

    def save(resource, record, expected=(200,)):
        return request("/identity/admin/" + resource, admin, record, expected)

    overview = "/identity/overview"
    w = request(overview, admin)["workspace"]
    line = next(p for p in w["projects"] if p["key"] == "line-a")
    assert line["enabled"]
    tenant = dict(key="corporate", name="政企专线", enabled=True, version=0)
    project = dict(key="workspace-west", name="西区", tenant=tenant["key"], enabled=True, version=0)
    key = project["key"]
    save("tenant", tenant)
    save("tenant", tenant, (409,))
    save("project", project)
    save("project", dict(project, version=1, tenant=line["tenant"]), (409,))
    main_dept = dict(key="region", name="地区公司", parent=None, version=0)
    save("department", main_dept)
    save("department", dict(key="noc", name="网络值班", parent="region", version=0))
    save("department", dict(main_dept, version=1, parent="noc"), (400,))
    save("account", dict(username=name, displayName="值班员", password=temporary, enabled=True,
                         superAdmin=False, department="noc", version=0))
    user = login(name, temporary)
    request("/identity/password", user, dict(currentPassword=temporary, password=changed))
    user = login(name, changed)
    assert not request(overview, user)["workspace"]["projects"]
    request("/identity/enter", user, dict(project=key), DENY)
    request("/identity/admin/tenant", user, tenant, DENY)
    owner = enter(admin, key)
    elevated = request("/v1/me", owner)
    assert elevated["role"] == "OWNER" and elevated["project"] == key
    assert elevated["user"] == "u." + root and elevated["channel"] == "CONSOLE"
    request("/v1/me", admin, expected=DENY)
    request(overview, owner, expected=DENY)
    print("PASS CAS, immutable tenant, organization cycle, no inherited grants, separate credentials")

    role = dict(project=key, key="noc-read", name="值班查看", baseRole="VIEWER", maxInFlight=3,
                rights=dict(agents=[], documents=[], objects=["current_date"]), version=0)
    save("role", dict(role, baseRole="OWNER"), (400,))
    save("role", dict(role, rights=dict(agents=["missing"], documents=[], objects=[])), (400,))
    save("role", role)
    grant = dict(project=key, username=name, role=role["key"], enabled=True, version=0)
    save("grant", dict(grant, project="line-a"), (409,))
    save("grant", grant)
    view = request(overview, user)["workspace"]
    assert [p["key"] for p in view["projects"]] == [key]
    assert [t["key"] for t in view["tenants"]] == [tenant["key"]]
    assert not view["departments"] and all(g["username"] == name for g in view["grants"])
    request("/identity/enter", user, dict(project="line-a"), DENY)
    ticket = enter(user, key)
    viewer = request("/v1/me", ticket)
    assert viewer["role"] == "VIEWER" and viewer["maxInFlight"] == 3
    request("/admin/agents", ticket, expected=DENY)
    separate = enter(admin, key)
    save("role", dict(role, version=1, baseRole="DEVELOPER"))
    assert request("/v1/me", separate)["role"] == "OWNER"
    request("/v1/me", ticket, expected=DENY)
    ticket = enter(user, key)
    assert request("/v1/me", ticket)["role"] == "DEVELOPER"
    save("grant", dict(grant, version=1, enabled=False))
    request("/v1/me", ticket, expected=DENY)
    request("/identity/enter", user, dict(project=key), DENY)
    save("grant", dict(grant, version=2, role="ADMIN"))
    request("/v1/me", ticket, expected=DENY)
    ticket = enter(user, key)
    assert request("/v1/me", ticket)["role"] == "ADMIN"
    request("/admin/agents", ticket)
    print("PASS project-scoped roles, target validation, member revocation, no ticket resurrection")

    for kind, item in [("project", project), ("tenant", tenant)]:
        save(kind, dict(item, version=1, enabled=False))
        assert not request(overview, user)["workspace"]["projects"]
        request("/v1/me", ticket, expected=DENY)
        request("/identity/enter", admin, dict(project=key), DENY)
        save(kind, dict(item, version=2, enabled=True))
        request("/v1/me", ticket, expected=DENY)
        ticket = enter(user, key)

    save("project", dict(line, enabled=False))
    request("/v1/me", original, expected=DENY)
    save("project", dict(line, version=line["version"] + 1))
    assert request("/v1/me", original) == before
    assert request("/v1/me", ticket)["project"] == key
    print("PASS project/tenant stop, live grant recheck, legacy API resumes with unchanged credential")


if __name__ == "__main__":
    main()
