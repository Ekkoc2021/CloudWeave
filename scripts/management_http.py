"""Black-box management contract smoke test. Creates synthetic records in a disposable DB."""
import argparse
import base64
import collections
import http.client
import json
import os
import re
import secrets
import subprocess
import tempfile
import time
from pathlib import Path
from contextlib import contextmanager

from jsonschema import Draft202012Validator, FormatChecker
from management_contract import JSON, OUTPUT, ROOT, SCIM, USERS, read


@contextmanager
def launch():
    url = os.environ["CW_DB_URL"]
    if os.getenv("CW_DB_TEST") != "true" or not re.fullmatch(
            r"jdbc:postgresql://(?:127\.0\.0\.1|localhost):\d+/cwtest\w+", url):
        raise SystemExit("Only CW_DB_TEST=true and a fresh loopback database named cwtest... are accepted")
    jar, = (ROOT / "server/target").glob("cloudweave-server-*.jar")
    env = {k: v for k, v in os.environ.items() if k.upper() in (
        "PATH", "SYSTEMROOT", "JAVA_HOME", "TEMP", "TMP", "HOME", "USERPROFILE", "LANG",
        "CW_DB_URL", "CW_DB_USER", "CW_DB_PASSWORD")}
    env.update({"CW_" + k + "_TOKEN": secrets.token_urlsafe(36)
                for k in ("ADMIN", "USER", "SECOND", "SETUP", "SCIM")})
    env.update(CW_PORT="0", CW_BIND="127.0.0.1", CW_SCIM_ISSUER="https://example.invalid",
               CW_MFA_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
               CW_OPERATOR_PROJECT="line-a")
    with tempfile.TemporaryDirectory() as home, (Path(home) / "startup.log").open("wb") as log:
        app = subprocess.Popen(["java", "-jar", str(jar)], cwd=home, env=env, stdout=log,
                               stderr=subprocess.STDOUT)
        try:
            for _ in range(180):
                time.sleep(.5)
                output = Path(log.name).read_bytes()
                if app.poll() is not None:
                    # Do not dump Spring configuration or credentials.
                    raise RuntimeError("Spring failed to start (exit %s)" % app.returncode)
                match = re.search(rb"Tomcat started on port (\d+)", output)
                if match and re.search(rb"Started \w+ in [\d.]+ seconds", output):
                    yield int(match[1]), env
                    return
            raise RuntimeError("Spring startup timed out")
        finally:
            if app.poll() is None:
                app.terminate()
                try:
                    app.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait()


class Client:
    def __init__(self, port):
        self.port = port
        self.doc = read(OUTPUT)
        self.validator = Draft202012Validator(self.doc, format_checker=FormatChecker())
        self.operations = set()
        self.observed = collections.defaultdict(collections.Counter)
        self.counts = collections.Counter()

    def check(self, shape, data, where):
        errors = list(self.validator.evolve(schema=shape).iter_errors(data))
        if errors:
            first = errors[0]
            raise AssertionError(f"{where} {first.json_path}: {first.validator} {list(first.schema_path)}")

    def call(self, method, template, token=None, data=None, expected=200, *, path=None, query="", upload=False):
        where = method + " " + template
        op = self.doc["paths"][template][method.lower()]
        headers = {}
        if token:
            headers["Authorization"] = "Bearer " + token
        payload = None
        if data is not None:
            media = SCIM if template.startswith(USERS) else JSON
            if upload:
                media = "multipart/form-data"
            if expected < 300:
                self.check(op["requestBody"]["content"][media]["schema"], data, where + " request")
            headers["Content-Type"] = media
            if upload:
                boundary = secrets.token_hex(16)
                headers["Content-Type"] += "; boundary=" + boundary
                parts = []
                for name, value in data.items():
                    file = '; filename="case.txt"' if name == "file" else ""
                    parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"{file}\r\n\r\n{value}\r\n')
                payload = ("".join(parts) + "--" + boundary + "--\r\n").encode()
            else:
                payload = json.dumps(data).encode()
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=15)
        try:
            connection.request(method, (path or template) + query, payload, headers)
            response = connection.getresponse()
            raw = response.read()
        finally:
            connection.close()
        status = response.status
        if status != expected:
            raise AssertionError(f"{where} expected {expected}, got {status}")
        shape = op["responses"][str(status)]
        if "$ref" in shape:
            shape = self.doc["components"]["responses"][shape["$ref"].split("/")[-1]]
        if status == 201:
            assert response.getheader("Location", "").startswith(USERS + "/")
        if status < 300:
            self.operations.add(where)
        self.counts[status] += 1
        self.observed[where][str(status)] += 1
        if not raw:
            assert "content" not in shape or (template.startswith(USERS) and status == 401), where
            return
        media = response.getheader("Content-Type", "").split(";")[0]
        assert media in shape["content"], (where, media)
        value = json.loads(raw) if "json" in media else raw.decode()
        self.check(shape["content"][media]["schema"], value, where + " response")
        return value


def workspace(call, session):
    def change(action, **body):
        return call("POST", "/identity/admin/" + action, session, body)

    change("tenant", key="city85", name="市公司", enabled=True, version=0)
    change("project", key="metro85", name="城域网", tenant="city85", enabled=True, version=0)
    change("department", key="ops85", name="维护中心", version=0)
    change("role", key="observer", name="观察员", project="metro85", version=0, baseRole="VIEWER",
           maxInFlight=2, rights={"agents": [], "objects": [], "documents": []})
    name = "member85"
    change("account", username=name, displayName="演练成员", department="ops85", password=secrets.token_urlsafe(24),
           enabled=True, superAdmin=False, version=0)
    change("grant", username=name, project="metro85", role="observer", enabled=True, version=0)
    ticket = call("POST", "/identity/enter", session, {"project": "metro85"})["token"]
    call("GET", "/admin/agents", ticket)
    call("POST", "/v1/console/logout", ticket)
    call("GET", "/admin/agents", ticket, expected=401)
    plan = change("offboarding/preview", username=name)
    change("reset", username=name, version=plan["version"], password=secrets.token_urlsafe(24))
    def confirm(p):
        return dict(username=name, confirm=name, version=p["version"], snapshot=p["snapshot"], reason="合成演练结束")
    call("POST", "/identity/admin/offboarding/execute", session, confirm(plan), 409)
    change("offboarding/execute", **confirm(change("offboarding/preview", username=name)))
    user = call("GET", "/identity/overview", session)
    assert next(x for x in user["accounts"] if x["username"] == name)["offboarded"]


def resources(call, admin):
    skill = {"name": "核验", "summary": "查询前核验专线", "loading": "INLINE",
             "instructions": "先核对专线号", "agents": ["line85"], "search": False, "tools": []}
    call("PUT", "/admin/skills/{key}", admin, {"expectedRevision": 0, "enabled": True,
         "config": skill}, path="/admin/skills/check85")
    package = call("GET", "/admin/skills/{ref}/export", admin, path="/admin/skills/check85@1/export")
    assert call("POST", "/admin/skills/import", admin, package) == skill
    call("POST", "/admin/skills/{key}/retire", admin, {"expectedRevision": 1},
         path="/admin/skills/check85/retire")
    retrieval = {"name": "专线证据", "mode": "KEYWORD", "additionalBases": [], "candidateK": 5,
                 "recallK": 10, "vectorWeight": 1}
    call("PUT", "/admin/retrieval/{key}", admin, {"expectedRevision": 0, "enabled": True,
         "config": retrieval}, path="/admin/retrieval/line85")
    call("POST", "/v1/inbox/messages/read-all", admin)
    call("POST", "/v1/inbox/messages/read-all", admin, {"through": 0}, 400)
    policy = {"version": 0, "enabled": False, "cooldownSeconds": 60, "maxReminders": 3,
              "warnSeconds": 300, "escalateSeconds": 120, "handoverMinutes": 30, "mcpSlaMinutes": 1440}
    call("PUT", "/admin/inbox/policy", admin, policy)
    form = {"file": "专线演练案例。", "title": "合成案例", "chunkSize": 400, "overlap": 20}
    call("POST", "/admin/knowledge-bases/{kb}/documents/{key}/jobs", admin, form, 202, upload=True,
         path="/admin/knowledge-bases/manual/documents/mock85/jobs")


def exercise(client, env):
    call = client.call
    admin = env["CW_ADMIN_TOKEN"]
    directory = env["CW_SCIM_TOKEN"]
    for path, ops in client.doc["paths"].items():
        for method, op in ops.items():
            if op["security"]:
                call(method.upper(), path, expected=401, path=re.sub(r"\{[^}]+\}", "sample", path))
    assert client.counts[401] == 103
    print("Anonymous denials:", client.counts[401])
    assert call("GET", "/learn/status")["enabled"]
    assert "<html" in call("GET", "/learn/{file}", path="/learn/learn.html").lower()
    call("GET", "/learn/{file}", expected=404, path="/learn/missing-lab.html")
    assert not call("GET", "/identity/status")["initialized"], "Use a fresh database"
    login = {"username": "trainer85", "password": secrets.token_urlsafe(24)}
    call("POST", "/identity/setup", data={**login, "displayName": "实验员", "setupToken": env["CW_SETUP_TOKEN"]})
    session = call("POST", "/identity/login", data=login)["token"]
    assert call("GET", "/identity/overview", session)["me"]["superAdmin"]
    call("GET", "/admin/agents", session, expected=401)
    call("GET", "/identity/overview", admin, expected=401)
    call("GET", "/admin/agents", env["CW_USER_TOKEN"], expected=403)
    scim = {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
            "userName": "tester85", "externalId": "scim-85"}
    call("POST", USERS, directory, {**scim, "active": False}, 400)
    user = call("POST", USERS, directory, scim, 201)
    uri = USERS + "/" + user["id"]
    assert call("GET", USERS, directory)["totalResults"] == 1
    assert call("GET", USERS + "/{id}", directory, path=uri)["active"]
    patch = {"schemas": ["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
             "Operations": [{"op": "replace", "path": "active", "value": False}]}
    assert not call("PATCH", USERS + "/{id}", directory, patch, path=uri)["active"]
    draft = {"expectedRevision": 0, "spec": {"name": "专线助手", "description": "合成演练",
             "mode": "CHAT", "instructions": "解释模拟工单", "topK": 3, "timeoutSeconds": 30}}
    path = "/admin/agents/line85"
    call("PUT", "/admin/agents/{key}", admin, draft, path=path)
    call("PUT", "/admin/agents/{key}", admin, draft, 409, path=path)
    call("GET", "/admin/agents/{key}", admin, path=path)
    call("GET", "/admin/agents/{key}/releases", admin, path=path + "/releases")
    call("GET", "/admin/agents/{key}", env["CW_SECOND_TOKEN"], expected=404, path=path)
    call("GET", "/admin/governance/overview", admin, expected=400, query="?minutes=4")
    call("GET", "/admin/governance/statement", admin, query="?day=2025-01-01")
    form = {"file": "专线演练案例。", "chunkSize": 400, "overlap": 20}
    assert call("POST", "/admin/knowledge-bases/preview", admin, form, upload=True)
    workspace(call, session)
    resources(call, admin)
    view = call("GET", "/admin/instance", admin)
    for flag in [True, False]:
        result = call("PUT", "/admin/instance", admin, {"instance": view["instance"], "draining": flag})
        assert result["draining"] is flag
    call("GET", "/v1/inbox/messages", admin, expected=400, query="?limit=101")
    call("GET", "/admin/agents/{key}/releases", admin, expected=400, path=path + "/releases", query="?limit=0")
    call("GET", USERS, directory, expected=400, query="?filter=invalid")
    call("POST", "/v1/console/logout", admin, expected=403)
    for endpoint, ops in client.doc["paths"].items():
        if (endpoint.startswith(("/admin/", "/v1/")) and "{" not in endpoint and "get" in ops
                and not any(p["required"] for p in ops["get"].get("parameters", []))):
            call("GET", endpoint, admin)
    call("POST", "/identity/logout", session)
    call("GET", "/identity/overview", session, expected=401)
    assert len(client.operations) >= 69
    print("Distinct 2xx:", len(client.operations))
    print("HTTP", sum(client.counts.values()), dict(sorted(client.counts.items())))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, help="new JSON file with paths and status counts only")
    options = parser.parse_args()
    with launch() as (port, environment):
        client = Client(port)
        exercise(client, environment)
    if options.report:
        report = {"fixture": "synthetic-loopback", "requests": sum(client.counts.values()),
                  "operationsWithSuccess": len(client.operations), "observed": client.observed}
        with options.report.open("x", encoding="utf-8", newline="\n") as report_file:
            json.dump(report, report_file, ensure_ascii=False, indent=2, sort_keys=True)
            report_file.write("\n")
