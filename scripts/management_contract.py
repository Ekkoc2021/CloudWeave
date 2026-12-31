"""Compile the internal API document. Source of truth: Spring/Jackson + reviewed wire overrides."""
import argparse
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "docs/management.openapi.json"
INVENTORY = ROOT / "server/target/contract-inventory.json"
LABELS = Path(__file__).with_name("management_operations.json")
JSON = "application/json"
SCIM = "application/scim+json"
USERS = "/identity/scim/v2/Users"
PUBLIC = {"/identity/" + name for name in ("status", "setup", "login", "ldap", "oidc/start", "oidc/callback")}
TEXT = {"type": "string"}
FLAG = {"type": "boolean"}
INT = {"type": "integer"}
TIMESTAMP = {"type": "string", "format": "date-time"}
USERNAME = {"type": "string", "pattern": r"^[a-z][a-z0-9._-]{2,47}$"}


def read(path):
    return json.loads(path.read_text("utf-8-sig"))


def ref(name):
    return {"$ref": "#/components/schemas/" + name}


def array(item):
    return {"type": "array", "items": item}


def nullable(item):
    return {"anyOf": [item, {"type": "null"}]}


def record(required=None, **fields):
    return {"type": "object", "additionalProperties": False, "properties": fields,
            "required": sorted(fields) if required is None else required.split()}


def counters(names):
    return record(**dict.fromkeys(names.split(), INT))


def resource_schemas():
    """Operations uses JDBC maps. Keep the selected SQL aliases, including snake case and nulls."""
    usage = record(run_id=nullable(TEXT), origin=TEXT, model=TEXT, revision=INT,
                   decision=TEXT, input_tokens=INT, output_tokens=INT, cost_nano=INT, basis=TEXT,
                   outcome=TEXT, elapsed_ms=nullable(INT), created_at=TIMESTAMP)
    stats = {key: nullable({"type": "number"}) for key in "p50 p95 p99 queue_p95 lock_p95_us".split()}
    totals = record(model=TEXT, revision=INT, origin=TEXT, basis=TEXT,
                    input_rate=INT, output_rate=INT, calls=INT, input_tokens=INT,
                    output_tokens=INT, cost_nano=INT)
    return {
        "Overview": record(
            load=counters("queued running searches limit"), minutes=INT, revision=INT,
            traffic=counters("requests rejected searches rpm qps"),
            runs=record(runs=INT, failures=INT, **stats),
            usage=counters("calls downgraded blocked estimates stale unpriced tpm daily_nano"),
            alerts=array(TEXT), circuits=array(ref("Out_CircuitBreaker_State")), recent=array(usage),
            reasons=array(record(outcome=TEXT, occurrences=INT))),
        "Statement": record(day={"type": "string", "format": "date"}, entries=array(totals),
                            ledgerNano=INT, counterNano=INT, differenceNano=INT),
        "Schedule": record(job_key=TEXT, version=INT, enabled=FLAG, flow_ref=TEXT, cron_expr=TEXT,
                           next_at=nullable(TIMESTAMP), last_run=nullable(TEXT), last_result=nullable(TEXT)),
        "Handover": record(actor=TEXT, action=TEXT, version=INT, primary=nullable(TEXT),
                           backup=nullable(TEXT), reason=nullable(TEXT), createdAt=TIMESTAMP),
    }


def scim_schemas():
    def urn(name):
        return {**array({"type": "string", "const": "urn:ietf:params:scim:" + name}),
                "minItems": 1, "maxItems": 1}

    replace = {"type": "string", "pattern": "^[Rr][Ee][Pp][Ll][Aa][Cc][Ee]$"}
    off = {"type": "boolean", "const": False}
    step = {"oneOf": [
        record(op=replace, path={"type": "string", "pattern": "^[Aa][Cc][Tt][Ii][Vv][Ee]$"}, value=off),
        record(op=replace, value=record(active=off))]}
    return {
        "DirectoryUser": record(
            "schemas userName externalId", schemas=urn("schemas:core:2.0:User"), userName=USERNAME,
            externalId={"type": "string", "pattern": "^[!-~]{1,255}$"},
            displayName={"type": "string", "minLength": 1, "maxLength": 128},
            active={"type": "boolean", "const": True}),
        "DisableUser": record(schemas=urn("api:messages:2.0:PatchOp"),
                              Operations={**array(step), "minItems": 1, "maxItems": 1}),
        "DirectoryError": record(schemas=array(TEXT), status=TEXT, detail=TEXT),
    }


def overrides(schemas):
    """Describe checks outside Bean Validation and responses declared Object in MVC."""
    schemas.update(resource_schemas())
    schemas.update(scim_schemas())
    schemas.update({
        "Acknowledged": record(ok={"type": "boolean", "const": True}),
        "LoginStatus": record(initialized=FLAG, setupEnabled=FLAG, oidcEnabled=FLAG, ldapEnabled=FLAG,
                              mfaAvailable=FLAG, mfaRequired=FLAG),
        "Workspace": record(me=ref("Out_LoginAccounts_Account"), accounts=array(ref("Out_LoginAccounts_Account")),
                            workspace=ref("Out_WorkspaceDirectory_Snapshot"), events=array(ref("Out_LoginEvents_Event")),
                            sessions=array(ref("Out_LoginSessions_Session"))),
        "FederatedLogin": {"oneOf": [ref("Out_LoginSessions_Login"), ref("Out_LoginManager_Unbound")]},
    })
    for k, fields in {
        "LoginApi_Setup": "setupToken username displayName password",
        "LoginApi_Login": "username password", "LoginApi_Password": "currentPassword password",
        "LoginApi_Revoke": "id", "LoginApi_Enter": "project",
        "LoginAccounts_Update": "username displayName enabled superAdmin version",
        "LoginAccounts_Reset": "username version", "OffboardingApi_Selection": "username",
        "Offboarding_Confirm": "confirm reason snapshot username version",
        "ReviewerLinkApi_Proof": "project token version", "Drain_Change": "instance draining",
        "WorkspaceDirectory_Department": "key name version", "WorkspaceDirectory_Tenant": "key name enabled version",
        "WorkspaceDirectory_Project": "key name tenant enabled version",
        "WorkspaceDirectory_Grant": "username project role enabled version",
        "WorkspaceDirectory_Role": "key name baseRole project rights maxInFlight version",
        "DutyStore_Policy": "version enabled cooldownSeconds maxReminders escalateSeconds warnSeconds handoverMinutes mcpSlaMinutes",
    }.items():
        model = schemas["In_" + k]
        assert set(fields.split()) <= model["properties"].keys(), k
        model["required"] = sorted(fields.split())
    for name, model in schemas.items():
        if name.startswith("In_"):
            for prop, field in model["properties"].items():
                if prop in ("currentPassword", "password", "setupToken", "otp", "token"):
                    field["writeOnly"] = True
                if prop == "username" and name != "In_LoginApi_Login":
                    field.update(USERNAME)
                if prop == "password" and name not in ("In_LoginApi_Login", "In_LoginApi_Mfa"):
                    field.update(minLength=12, maxLength=72, description="至少 12 个字符，UTF-8 最多 72 字节。")
    schemas["Out_LoginSessions_Login"]["required"] = sorted(schemas["Out_LoginSessions_Login"]["properties"])
    schemas["Out_LoginManager_Unbound"]["required"] = ["unboundSubject"]
    schemas["In_ReviewerLinkApi_Proof"]["properties"]["token"]["pattern"] = "^cw8_m_[A-Za-z0-9_-]{43}$"
    schemas["In_SkillApi_Package"]["properties"]["format"]["const"] = "cloudweave-skill-v1"
    confirm = schemas["In_Offboarding_Confirm"]["properties"]
    confirm["reason"].update(minLength=4, maxLength=180)
    confirm["confirm"]["description"] = "逐字输入待离职账号，与 username 相同。"
    policy = schemas["In_DutyStore_Policy"]
    policy["description"] = "临期提醒提前量须大于升级提前量。启用时主备必须不同。"
    policy.update({"if": {"properties": {"enabled": {"const": True}}},
                   "then": {"required": ["primary", "backup"]}})
    for name, bounds in {"cooldownSeconds": (5, 3600), "maxReminders": (1, 10), "warnSeconds": (2, 86400),
                         "escalateSeconds": (1, 86399), "handoverMinutes": (1, 1440), "mcpSlaMinutes": (1, 10080)}.items():
        policy["properties"][name].update(minimum=bounds[0], maximum=bounds[1])


def business_rules(schemas):
    schemas["In_McpContracts_Decision"]["properties"]["status"]["enum"] = ["APPROVED", "REJECTED", "REVOKED"]
    oidc = schemas["In_LoginApi_Oidc"]["properties"]
    for key in ["binding", "state"]:
        oidc[key]["pattern"] = "^[A-Za-z0-9_-]{43}$"
    oidc["code"].update(minLength=1, maxLength=4096, writeOnly=True, pattern=r"\S")
    profile = schemas["In_MemberProfile"]
    fields = profile["properties"]
    fields["channel"]["enum"] = ["KEY", "ENTERPRISE"]
    fields["role"]["enum"] = ["ADMIN", "DEVELOPER", "VIEWER"]
    enterprise = {"type": "string", "pattern": r"^\S(?:.*\S)?$"}
    profile["allOf"] = [
        {"if": {"properties": {"role": {"const": "ADMIN"}}},
         "then": {"properties": {"delegable": {"const": False}}}},
        {"if": {"properties": {"channel": {"const": "ENTERPRISE"}}},
         "then": {"required": ["clientId", "subject"], "properties": {"clientId": enterprise, "subject": enterprise}},
         "else": {"not": {"anyOf": [{"required": ["clientId"]}, {"required": ["subject"]}]}}},
    ]
    schemas["In_RegressionApi_Bind"].update({
        "if": {"properties": {"enabled": {"const": True}}}, "then": {"required": ["suiteId"]}})
    schedule = schemas["In_FlowSchedules_Change"]["properties"]
    schedule["cron"]["pattern"] = "^0 "
    schedule["input"].update({"not": {"required": ["conversationId"]}, "description": "定时流程使用独立会话。"})
    model = schemas["In_ModelProfile"]
    model["allOf"] = [
        {"if": {"properties": {"kind": {"const": "CHAT"}}}, "then": {"required": ["maxTokens"]},
         "else": {"properties": {"tools": {"const": False}, "streaming": {"const": False}},
                  "not": {"anyOf": [{"required": ["temperature"]}, {"required": ["maxTokens"]}]}}},
        {"if": {"required": ["thinking"], "properties": {"thinking": {"const": True}}},
         "then": {"required": ["streaming"], "properties": {"streaming": {"const": True}, "kind": {"const": "CHAT"}}}},
    ]
    # A studio contract is itself a bounded JSON schema, validated recursively by ContractSchema.
    studio_schema = {
        "type": "object", "description": "根为封闭对象。最多 32 个属性，嵌套深度及枚举等约束见 ContractSchema。",
        "required": ["type", "properties", "additionalProperties"],
        "properties": {"type": {"const": "object"}, "additionalProperties": {"const": False},
                       "properties": {"type": "object", "maxProperties": 32,
                                      "additionalProperties": {"type": "object"}},
                       "required": array(TEXT)}}
    schemas["StudioContract"] = studio_schema
    for key in ("input", "output"):
        for prefix in ("In_", "Out_"):
            schemas[prefix + "StudioSpec"]["properties"][key] = nullable(ref("StudioContract"))
    schemas["Out_McpContracts_Preview"]["properties"]["schema"] = {"type": "object"}
    schemas["Out_McpDirectory_Registration"]["properties"]["contract"] = nullable(
        {"type": "object", "description": "工具发现或登记时保留的协议对象，字段随适配协议变化。"})
    schemas["In_MessageApi_ReadRange"]["properties"]["through"]["minimum"] = 1
    schemas["In_WorkspaceDirectory_Role"]["properties"]["baseRole"]["enum"] = [
        "ADMIN", "DEVELOPER", "REVIEWER", "VIEWER"]
    schemas["In_DutyService_Change"].update({
        "if": {"properties": {"action": {"const": "OFFER"}}}, "then": {"required": ["target"]}})
    schemas["In_LoginApi_Mfa"]["description"] = "本地密码账号在开始绑定、停用时还需当前密码。"
    schemas["In_LoginAccounts_Reset"]["description"] = "重置本地账号须提供新密码。外部账号仅允许清除 MFA。"
    schemas["In_LoginAccounts_Update"]["description"] = (
        "新建本地账号须提供密码。外部账号仅绑定一种外部身份，不可指定本地密码或超级管理员。")
    schemas["Out_Fault_Problem"]["required"] = ["code", "message", "retryable", "traceId"]


def credential(path):
    if path in PUBLIC or path.startswith("/learn/"):
        return None
    if path.startswith(USERS):
        return "Directory"
    return "Console" if path.startswith("/identity/") else "Project"


def content(schema, media=JSON):
    types = [media, JSON] if media == SCIM else [media]
    return {"content": {m: {"schema": schema} for m in types}}


def error_responses():
    statuses = {"400": "入参或业务约束不满足", "401": "凭据缺失、无效或过期", "403": "权限或资源范围不足",
                "404": "资源不可见或不存在", "409": "版本或状态冲突，重新读取后再决定",
                "429": "请求过频或额度受限", "502": "上游协议或调用失败", "503": "服务暂不可用",
                "default": "其他错误。按 code 和 retryable 决策，写请求先核对执行结果。"}
    result = {k: {"description": v, **content(ref("Out_Fault_Problem"))} for k, v in statuses.items()}
    result["429"]["headers"] = {"Retry-After": {"description": "服务端提供时按秒等待", "schema": INT}}
    result["ScimError"] = {"description": "目录操作失败。过滤器拒绝时可能无正文。",
                           **content({"oneOf": [ref("DirectoryError"), ref("Out_Fault_Problem")]}, SCIM)}
    return result


def request(operation, path, route):
    params = route["parameters"]
    body = route.get("body")
    media = JSON
    if path.startswith(USERS) and body is not None:
        body = ref("DirectoryUser" if path == USERS else "DisableUser")
        media = SCIM
    if any(p["schema"].get("format") == "binary" for p in params):
        params, form = ([p for p in params if p["in"] == location] for location in ("path", "query"))
        body = record(" ".join(p["name"] for p in form if p["required"]),
                      **{p["name"]: p["schema"] for p in form})
        body["properties"]["chunkSize"].update(minimum=200, maximum=1600)
        body["properties"]["overlap"].update(minimum=0, maximum=400, description="最多为 chunkSize 的四分之一")
        media = "multipart/form-data"
    if body is not None:
        needed = {"/identity/oidc/start": ["binding"], "/identity/oidc/callback": ["binding", "code", "state"],
                  "/identity/mfa/disable": ["otp"], "/identity/mfa/confirm": ["otp"]}.get(path)
        if needed:
            body = {"allOf": [body, {"type": "object", "required": needed}]}
        if not body:
            raise ValueError("Describe request of " + path)
        operation["requestBody"] = {"required": route.get("bodyRequired", True), **content(body, media)}
    if params:
        operation["parameters"] = params
    for param in params:
        name = param["name"]
        field = param["schema"]
        if name == "file":
            field["pattern"] = r"^[a-z][a-z0-9-]{0,63}\.html$"
        if name == "minutes":
            field["enum"] = [5, 15, 60]
        if name == "limit":
            field.update(minimum=1, maximum=50 if "/mcp/" in path else 100)
        if name in ("before", "beforeRevision"):
            field["minimum"] = 1
        if name == "offset":
            field["minimum"] = 0
        if name == "q":
            field["maxLength"] = 120
        if path == USERS and name == "count":
            param["description"] = "服务端裁剪到 0–100。"
        if path == USERS and name == "filter":
            param["example"] = 'userName eq "tester85"'


# MVC declarations with Map/Object returns. A new unresolved endpoint should fail the compiler.
RESPONSES = {
    "GET /identity/status": ref("LoginStatus"),
    "GET /identity/overview": ref("Workspace"),
    "GET /learn/status": record(enabled=FLAG),
    "GET /admin/governance/overview": ref("Overview"),
    "GET /admin/governance/statement": ref("Statement"),
    "GET /admin/workflow-schedules": array(ref("Schedule")),
    "PUT /admin/workflow-schedules/{key}": record(version=INT, nextAt=TIMESTAMP),
    "DELETE /admin/workflow-schedules/{key}": record(version=INT),
    "GET /admin/inbox/history": array(ref("Handover")),
    "POST /identity/admin/sync": ref("Out_LoginAccounts_Sync"),
    "POST /identity/enter": ref("Out_LoginSessions_Ticket"),
    "POST /identity/ldap": ref("FederatedLogin"),
    "POST /identity/login": ref("Out_LoginSessions_Login"),
    "POST /identity/mfa/start": ref("Out_LoginManager_Enrollment"),
    "POST /identity/oidc/callback": ref("FederatedLogin"),
    "POST /identity/oidc/start": record(url=TEXT),
}
for suffix in ("admin/account admin/department admin/grant admin/offboarding/execute admin/project admin/reset "
               "admin/role admin/tenant link-personal-key link-reviewer logout mfa/confirm mfa/disable "
               "password revoke setup").split():
    RESPONSES["POST /identity/" + suffix] = ref("Acknowledged")
for suffix in ("console/logout", "inbox/handover", "inbox/remind"):
    RESPONSES["POST /v1/" + suffix] = ref("Acknowledged")


def responses(key, path, route):
    scim = path.startswith(USERS)
    media = SCIM if scim else {"/learn/{file}": "text/html", "/admin/governance/metrics": "text/plain"}.get(path, JSON)
    status = "201" if key == "POST " + USERS else str(route["status"])
    result = RESPONSES.get(key, route["result"])
    success = {"description": {"201": "目录账号已创建", "202": "已入队，等待异步处理",
                               "204": "已删除，无正文"}.get(status, "成功")}
    if status != "204":
        if not result or result == {"type": "object", "additionalProperties": {}}:
            raise ValueError("Describe result of " + key)
        success.update(content(result, media))
    if status == "201":
        success["headers"] = {"Location": {"schema": TEXT, "description": "新建用户的相对地址"}}
    table = {status: success}
    if path.startswith("/learn/"):
        if media == "text/html":
            table["404"] = {"description": "学习开关关闭、文件未打包或名称不合法"}
        return table
    errors = ["400", "401", "403", "404", "409", "429", "default"]
    if "/mcp/" in path or "/models/" in path or path.startswith("/identity/"):
        errors += ["502", "503"]
    if scim:
        errors = ["400", "401", "403", "404", "409", "default"]
    for err in errors:
        table[err] = {"$ref": "#/components/responses/" + ("ScimError" if scim else err)}
    return table


def used_models(schemas, *roots):
    found = {}

    def visit(obj):
        if isinstance(obj, list):
            for item in obj:
                visit(item)
        if isinstance(obj, dict):
            link = obj.get("$ref", "")
            if link.startswith("#/components/schemas/"):
                name = link.split("/")[-1]
                if name not in found:
                    found[name] = schemas[name]
                    visit(found[name])
            for item in obj.values():
                visit(item)
    for root in roots:
        visit(root)
    return found


def normalized(key):
    return re.sub(r"\{[^}]+\}", "{}", key)


def verify_coverage(routes, doc):
    indexed = set()
    assert len(set(map(normalized, doc["paths"]))) == len(doc["paths"]), "Equivalent path templates"
    for source in OUTPUT.parent.glob("*.openapi.json"):
        if source != OUTPUT:
            api = read(source)
            prefix = api.get("servers", [{"url": ""}])[0]["url"]
            for path, operations in api["paths"].items():
                for method in set(operations) & {"get", "post", "delete", "patch", "put"}:
                    key = normalized(method.upper() + " " + prefix + path)
                    assert key not in indexed, key
                    indexed.add(key)
    for path, ops in doc["paths"].items():
        for verb in ops:
            key = normalized(verb.upper() + " " + path)
            assert key not in indexed, key
            indexed.add(key)
    actual = {normalized(key) for key in routes}
    assert actual == indexed and len(actual) == len(routes), actual ^ indexed


def generate():
    inventory = read(INVENTORY)
    routes = inventory["routes"]
    schemas = inventory["schemas"]
    overrides(schemas)
    business_rules(schemas)
    paths = {}
    identifiers = set()
    for key, (summary, description) in read(LABELS).items():
        method, path = key.split(" ")
        route = routes[key]
        # MVC calls the same segment "name" on PUT and "kb" on DELETE. OpenAPI requires one path item.
        if path == "/admin/knowledge-bases/{name}/documents/{key}":
            path = path.replace("{name}", "{kb}")
            for param in route["parameters"]:
                if param["in"] == "path" and param["name"] == "name":
                    param["name"] = "kb"
        name = method.lower() + "".join(w[:1].upper() + w[1:] for w in re.findall("[a-zA-Z0-9]+", path))
        assert name not in identifiers, name
        identifiers.add(name)
        auth = credential(path)
        if path.startswith("/admin/access/") or path.startswith("/admin/workflow-schedules"):
            description += " 要求项目 OWNER。"
        if path == "/admin/instance":
            description += " 要求部署方指定的运维项目 OWNER。"
        if path.startswith("/identity/admin/"):
            description += " 要求超级管理员会话。"
        tag = path.split("/")[2] if path.startswith(("/admin/", "/v1/")) else path.split("/")[1]
        operation = {"summary": summary, "description": description, "operationId": name,
                     "tags": ["scim" if auth == "Directory" else tag],
                     "security": [{auth: []}] if auth else [], "x-handler": route["handler"]}
        request(operation, path, route)
        operation["responses"] = responses(key, path, route)
        paths.setdefault(path, {})[method.lower()] = operation
    errors = error_responses()
    doc = {
        "openapi": "3.1.0",
        "info": {"title": "CloudWeave 管理、身份、待办与学习接口", "version": "1.0.0",
                 "description": "内部管理契约。相对服务根路径，不追加 /v1。凭据只通过 Authorization: Bearer 传递。"
                                "认证通过后仍检查项目、成员与资源权限。错误集合按调用方应处理的通用分支列出。"},
        "x-audience": "internal", "paths": paths,
        "components": {"responses": errors, "schemas": used_models(schemas, paths, errors),
                       "securitySchemes": {
                           k: {"type": "http", "scheme": "bearer", "description": desc}
                           for k, desc in {"Console": "平台登录会话令牌", "Directory": "SCIM 目录专用令牌",
                                           "Project": "项目票据或获准的项目密钥，注销只针对当前项目票据"}.items()}},
    }
    verify_coverage(routes, doc)
    print(f"Spring {len(routes)}, management {len(identifiers)}, schemas {len(doc['components']['schemas'])}")
    return doc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--validate", action="store_true", help="also run openapi-spec-validator")
    args = parser.parse_args()
    if not INVENTORY.is_file():
        parser.error("First run mvn -f server/pom.xml -Dtest=ContractInventoryTest clean test")
    doc = generate()
    if args.validate:
        from openapi_spec_validator import validate
        validate(doc)
        print("OpenAPI specification validation passed")
    if args.write:
        text = json.dumps(doc, ensure_ascii=False, indent=2, sort_keys=True)
        OUTPUT.write_text(text + "\n", "utf-8", newline="\n")
    elif doc != read(OUTPUT):
        raise SystemExit("Document drift. Check the generated diff with --write.")


if __name__ == "__main__":
    main()
