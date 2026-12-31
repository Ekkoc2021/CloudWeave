"""Fresh isolated fixture only. No external directory requests or real credentials."""
import json
import os
import secrets
import uuid
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from urllib.request import Request

from access_check import MEMBERS, grant, profile, rotate, save, scope
from resilience_check import app, model
from smoke import ADMIN, OTHER, request
from workspace_identity_check import BASE, DENY, enter, http, login, request as console

PREVIEW = "/identity/admin/offboarding/preview"
EXECUTE = "/identity/admin/offboarding/execute"
SCIM = "/identity/scim/v2/Users"
PROJECT = "line-a"


def scim(method, token, suffix="", body=None, expected=200):
    req = Request(BASE + SCIM + suffix,
                  data=None if body is None else json.dumps(body).encode(),
                  headers={"Content-Type": "application/scim+json", "Authorization": "Bearer " + token},
                  method=method)
    try:
        response = http.open(req, timeout=12)
    except HTTPError as error:
        response = error
    with response:
        if response.status != expected:
            raise AssertionError((method, SCIM, response.status, expected))
        return json.load(response) if expected < 300 else {}


def directory(root):
    scim("GET", root, expected=401)
    token = os.getenv("CW_SCIM_TOKEN")
    if not token:
        scim("GET", secrets.token_urlsafe(32), expected=401)
        print("PASS directory disabled by default (no active SCIM test requested)")
        return
    console("/identity/overview", token, expected=DENY)
    console("/v1/me", token, expected=DENY)
    assert scim("GET", token)["totalResults"] == 0
    user = dict(schemas=["urn:ietf:params:scim:schemas:core:2.0:User"], userName="directory-seat",
                displayName="目录坐席", externalId="fixture-directory-01", active=True)
    scim("POST", token, body=dict(user, userName="root-ops"), expected=409)
    scim("POST", token, body=dict(user, superAdmin=True), expected=400)
    new = scim("POST", token, body=user, expected=201)
    scim("POST", token, body=user, expected=409)
    assert new["active"] and new["userName"] == user["userName"]
    result = scim("GET", token, "?filter=userName%20eq%20%22directory-seat%22")
    assert result["totalResults"] == 1 and result["Resources"][0]["id"] == new["id"]
    scim("GET", token, "?filter=userName%20pr", expected=400)
    path = "/" + new["id"]
    patch = dict(schemas=["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
                 Operations=[dict(op="Replace", path="active", value=False)])
    scim("PATCH", token, "/" + str(uuid.uuid4()), patch, 404)
    for _ in range(2):
        assert not scim("PATCH", token, path, patch)["active"]
    patch["Operations"][0]["value"] = True
    scim("PATCH", token, path, patch, 400)
    overview = console("/identity/overview", root)
    managed = next(a for a in overview["accounts"] if a["username"] == user["userName"])
    assert managed["scim"] and managed["offboarded"] and not managed["enabled"]
    assert len([e for e in overview["events"] if e["action"] == "SCIM_OFFBOARD"]) == 1
    print("PASS isolated SCIM credential, no account takeover, ordinary account, filter and idempotent disable")


def main():
    initial = secrets.token_hex(20)
    console("/identity/setup", body=dict(setupToken=os.environ["CW_SETUP_TOKEN"], username="root-ops",
                                         displayName="演练管理员", password=initial))
    root = login("root-ops", initial)
    console(PREVIEW, root, dict(username="root-ops"), DENY)

    def admin(kind, row, expected=(200,)):
        return console("/identity/admin/" + kind, root, row, expected)

    def prepare(name, role):
        temporary, password = secrets.token_hex(20), secrets.token_hex(20)
        admin("account", dict(username=name, displayName="合成坐席", password=temporary,
                              enabled=True, superAdmin=False, version=0))
        console("/identity/password", login(name, temporary), dict(currentPassword=temporary, password=password))
        admin("grant", dict(username=name, project=PROJECT, role=role, version=0, enabled=True))
        return login(name, password), password

    def preview(name):
        return console(PREVIEW, root, dict(username=name))

    def command(before):
        return dict(username=before["username"], confirm=before["username"], reason="合成离职单 LAB-70",
                    snapshot=before["snapshot"], version=before["version"])

    agent = app("dialog", model("ok"), None)
    name = "ops-agent"
    seat, password = prepare(name, "VIEWER")
    ticket = enter(seat, PROJECT)
    console(PREVIEW, seat, dict(username=name), DENY)
    path = MEMBERS + "/" + name
    rights = scope([agent])
    save(path, profile(rights, delegable=True))
    personal = rotate(path)
    save(path, profile(scope()), token=OTHER)
    service = request(path + "/rotate", dict(expectedVersion=1, days=1), token=OTHER)["token"]
    before = preview(name)
    assert not before["keys"] and len(before["candidates"]) == 2
    console("/identity/link-personal-key", seat, dict(project=PROJECT, token=service), DENY)
    console("/identity/link-personal-key", seat, dict(project=PROJECT, token=personal))
    delegated = grant(personal, rights)["token"]
    console(EXECUTE, root, command(before), (409,))
    current = preview(name)
    assert current["sessions"] == 1 and current["tickets"] == 1 and len(current["grants"]) == 1
    assert len(current["keys"]) == 1 and current["keys"][0]["delegations"] == 1
    assert current["keys"][0]["source"] == "VERIFIED" and current["candidates"][0]["project"] == "line-b"
    console(EXECUTE, root, dict(command(current), confirm="other"), (400,))
    console(EXECUTE, seat, command(current), DENY)
    assert request("/v1/me", token=delegated)["channel"] == "DELEGATED"
    print("PASS self and member refused, personal proof, preview mismatch and explicit confirmation")

    def submit(_):
        return bool(console(EXECUTE, root, command(current), (200, 409)))

    with ThreadPoolExecutor(max_workers=3) as pool:
        assert sum(pool.map(submit, range(3))) == 1
    for auth in ticket, personal, delegated:
        console("/v1/me", auth, expected=DENY)
    console("/identity/overview", seat, expected=DENY)
    console("/identity/login", body=dict(username=name, password=password), expected=DENY)
    admin("account", dict(username=name, displayName=name, superAdmin=False, enabled=True,
                          version=current["version"] + 1), (409,))
    admin("grant", dict(username=name, project=PROJECT, role="VIEWER", version=2, enabled=True), (409,))
    save(path, profile(scope()), version=3, status=409)
    assert request("/v1/me", token=service)["project"] == "line-b"
    assert request("/v1/me", token=ADMIN)["role"] == "OWNER"
    print("PASS retirement won once, old session, ticket, key and delegation rejected, unrelated service preserved")

    reviewer = "ops-review"
    path = MEMBERS + "/" + reviewer
    rights = scope([agent], objects=["lookup_ticket/WO-21"])
    save(path, profile(rights, "ADMIN"))
    key = rotate(path)
    admin("role", dict(project=PROJECT, key="ops-review-role", name="审批", baseRole="REVIEWER",
                       rights=rights, maxInFlight=1, version=0))
    peer, _ = prepare(reviewer, "ops-review-role")
    console("/identity/link-reviewer", peer, dict(project=PROJECT, token=key, version=1))
    project_token = enter(peer, PROJECT)
    impact = preview(reviewer)
    assert impact["keys"][0]["source"] == "REVIEWER"
    console(EXECUTE, root, command(impact))
    console("/v1/me", project_token, expected=DENY)
    console("/v1/me", key, expected=DENY)
    print("PASS previously linked reviewer key and password access revoked together")
    directory(root)


if __name__ == "__main__":
    main()
