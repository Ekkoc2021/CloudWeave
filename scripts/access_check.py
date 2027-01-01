"""Disposable lab only. Loopback model + MCP fixtures, Docker PostgreSQL. No credentials in output."""
from concurrent.futures import ThreadPoolExecutor
from statistics import median
from time import perf_counter, sleep
import urllib.request
import json
import os
import uuid
from smoke import ADMIN, BASE, OTHER, TAG, VIEWER, request
from resilience_check import app, model, policy

MEMBERS = "/admin/access/members"
GRANTS = "/v1/delegations"
ME = "/v1/me"


def scope(agents=(), docs=(), objects=()):
    return dict(agents=list(agents), documents=list(docs), objects=list(objects))


def profile(resources, role="VIEWER", **options):
    result = dict(role=role, channel="KEY", enabled=True, delegable=False,
                  maxInFlight=1, rights=resources)
    result.update(options)
    return result


def save(path, p, version=0, **kwargs):
    return request(path, dict(expectedVersion=version, profile=p), "PUT", **kwargs)


def rotate(path, version=1):
    return request(path+"/rotate", dict(expectedVersion=version, days=1))["token"]


def grant(token, rights, seconds=180, status=200):
    return request(GRANTS, dict(rights=rights, seconds=seconds), token=token, status=status)


def start(token, key, message="question", status=202, **kwargs):
    return request("/v1/agents/"+key+"/runs", dict(message=message, **kwargs), token=token,
                   status=status, **{"Idempotency-Key": uuid.uuid4().hex})


def finish(token, run, expected="completed"):
    path = "/v1/runs/"+run["runId"]
    events = request(path+"/events", token=token)
    assert events[-1]["type"] == "run."+expected, events[-1]["type"]
    result = request(path, token=token)
    assert result["status"] == expected
    return result


def bench(tokens):
    samples = {k: [] for k in tokens}
    for i in range(35):
        order = list(tokens)[i % 3:] + list(tokens)[:i % 3]
        for name in order:
            begin = perf_counter()
            request(ME, token=tokens[name])
            elapsed = (perf_counter()-begin)*1000
            if i >= 5:
                samples[name].append(elapsed)
    for name, data in samples.items():
        print("GET /v1/me", name, "n=30 ms p50=%.2f p95=%.2f" % (median(data), sorted(data)[28]))


def main():
    member = MEMBERS + "/reader-" + TAG
    kb = "isolation-"+TAG
    ok = model("ok")
    agent = app("dialog", ok, None, historyTurns=2)
    slow = app("slow", model("latency"), None)
    ticket = model("no-tool", tools=True)
    options = dict(mode="AGENT", inputNames=["workOrderId"], tools=["lookup_ticket"])
    strict = app("tickets", ticket, None, requiredTools=["lookup_ticket"], **options)
    optional = app("optional", ticket, None, **options)
    vector = model("index-only")
    for doc in ("green", "red"):
        request("/admin/knowledge-bases/"+kb+"/documents/"+doc,
                dict(title=doc, text="INDEX_MARK common "+doc, embeddingRef=vector), "PUT")
    rag = app("private", ok, policy("lex", keywordFallback=True), mode="RAG", knowledgeBase=kb)
    docs = [kb+"/green"]
    objects = ["lookup_ticket/WO-21"]
    rights = scope([agent, slow, strict, optional, rag], docs, objects)
    p = profile(rights, delegable=True)
    request(ME, token="cw8_m_"+"a"*43, status=401)
    request(MEMBERS, token=VIEWER, status=403)
    save(member, p, token=OTHER, status=400)
    for invalid in (profile(rights, "OWNER"), profile(rights, "ADMIN", delegable=True),
                    profile(scope([agent], [kb+"/*"])), profile(scope([agent], docs, ["lookup_ticket/*"])),
                    profile(rights, channel="ENTERPRISE"), profile(scope(["ghost-"+TAG])),
                    profile(scope([agent], docs, ["unknown/123"])), profile(rights, maxInFlight=0)):
        save(member, invalid, status=400)
    save(member, p)
    save(member, p, status=409)
    token = rotate(member)
    request(member+"/rotate", dict(expectedVersion=1, days=1), status=409)
    assert request(ME, token=token)["role"] == "VIEWER"
    assert request("/v1/access", token=token)["documents"] == docs
    assert all(r["member"] != member.split("/")[-1] for r in request(MEMBERS, token=OTHER))
    assert token not in json.dumps(request(MEMBERS))
    enterprise = profile(scope([agent]), channel="ENTERPRISE", clientId="portal", subject=TAG)
    save(MEMBERS+"/sso-"+TAG, enterprise)
    save(MEMBERS+"/alias-"+TAG, enterprise, status=409)
    print("PASS identity, invalid scopes, project partition, enterprise uniqueness, version conflict")
    path = "/admin/agents/"+agent
    request(path, token=token, status=403)
    dev = MEMBERS+"/dev-"+TAG
    save(dev, profile(scope([agent]), "DEVELOPER"))
    developer = rotate(dev)
    draft = request(path, token=developer)
    request(path, dict(spec=draft["spec"], expectedRevision=draft["revision"]), "PUT", token=developer)
    request(path+"/publish", dict(revision=2), token=developer, status=403)
    request("/admin/agents/"+strict, token=developer, status=403)
    start(developer, strict, status=404)
    admin = MEMBERS+"/admin-"+TAG
    save(admin, profile(scope(), "ADMIN"))
    manager = rotate(admin)
    current = request("/admin/governance", token=manager)
    request("/admin/governance/overview", token=manager)
    request("/admin/governance", dict(expectedRevision=current["revision"], enabled=True,
            config=current["config"]), "PUT", token=manager, status=403)
    request("/admin/models", token=manager)
    request(MEMBERS, token=manager, status=403)
    request("/admin/access/audit", token=manager, status=403)
    print("PASS four roles, scoped drafts, independent publication and member management")
    search = "/v1/knowledge-bases/"+kb+"/search"
    query = dict(query="INDEX_MARK common red", topK=10)
    full = request(search, query)["items"]
    assert len(full) == 2
    hidden = "/v1/sources/"+next(it["sourceId"] for it in full if it["title"] == "red")
    green = "/v1/sources/"+next(it["sourceId"] for it in full if it["title"] == "green")
    assert [r["title"] for r in request(search, query, token=token)["items"]] == ["green"]
    request(hidden, token=token, status=404)
    request(green, token=OTHER, status=404)
    request(green, token=token)
    # Force >40 higher lexical matches, enough to exhaust the entire keyword candidate window.
    # The synthetic embedding provider rejects the query, leaving only the keyword branch.
    line = ("INDEX_MARK common red extra " * 20).strip() + "\n"
    chunks = 0
    for n in range(3):
        chunks += request("/admin/knowledge-bases/"+kb+"/documents/red"+str(n),
                          dict(title="private", text=line*15, embeddingRef=vector), "PUT")["chunks"]
    assert chunks > 40
    unrestricted = finish(ADMIN, start(ADMIN, rag, "common red extra"))
    assert unrestricted["citations"][0]["title"] == "private"
    result = finish(token, start(token, rag, "common red extra"))
    print("PASS before top-40: %d unauthorized candidates, owner=private, reader=green" % chunks)
    assert [c["title"] for c in result["citations"]] == ["green"]
    print("PASS shared KB filtered before rank, direct source and keyword fallback stay in scope")
    for bad in (scope([agent, rag]), scope([rag], [kb+"/red"]), scope([agent], [], ["lookup_ticket/WO-22"])):
        grant(token, bad, status=403)
    grant(token, scope([agent]), 901, 400)
    expired = grant(token, scope([agent]), 1)["token"]
    sleep(1.15)
    request(ME, token=expired, status=401)
    child = grant(token, scope([rag], docs))
    delegated = child["token"]
    grant(delegated, scope([rag]), status=403)
    start(delegated, agent, status=404)
    request(search, query, token=delegated, status=403)
    request(green, token=delegated, status=404)
    finish(delegated, start(delegated, rag, "INDEX_MARK common"))
    request(green, token=delegated)
    request(hidden, token=delegated, status=404)
    request(GRANTS+"/"+child["id"]+"/revoke", {}, token=OTHER, status=404)
    request(GRANTS+"/"+child["id"]+"/revoke", {}, token=token, status=204)
    request(ME, token=delegated, status=401)
    print("PASS narrowed single-agent delegation, source after citation only, recall")
    for who in (token, manager):
        start(who, strict, status=403, inputs={"workOrderId": "WO-22"})
    order = {"workOrderId": "WO-21"}
    finish(token, start(token, strict, "TICKET_CHECK", inputs=order))
    swapped = finish(token, start(token, strict, "TICKET_CHECK SWAP", inputs=order), "failed")
    assert swapped["error"]["code"] == "ACCESS_DENIED"
    result = finish(token, start(token, optional, "TICKET_CHECK", inputs={"workOrderId": "WO-22"}))
    assert "OK" in result["answer"]
    print("PASS required MCP denied before admission, allowed object, changed args denied, optional hidden")
    old = finish(token, start(token, agent, "QH73"))
    old_path = "/v1/runs/"+old["runId"]
    scoped = scope([agent])
    child = grant(token, scoped)["token"]
    request(old_path, token=child, status=404)
    request(old_path+"/events", token=developer, status=404)
    start(child, agent, conversationId=old["conversationId"], status=404)
    if os.getenv("CW_FUNCTIONAL_ONLY") != "1":
        bench(dict(bootstrap=VIEWER, member=token, delegated=child))
    run = start(token, slow)
    start(child, agent, status=429)
    req = urllib.request.Request(BASE+"/v1/runs/"+run["runId"]+"/events",
                                 headers={"Authorization": "Bearer "+token})
    with urllib.request.urlopen(req, timeout=5) as stream:
        assert stream.readline()
        begin = perf_counter()
        token2 = rotate(member, 2)
        tail = stream.read()
        elapsed = perf_counter()-begin
        assert elapsed < 4 and b"run.completed" not in tail
        print("PASS shared concurrency, rotate closes SSE within %.0f ms" % (elapsed*1000))
    request(ME, token=token, status=401)
    request(ME, token=child, status=401)
    request(old_path, token=token2, status=404)
    request(old_path+"/events", token=token2, status=404)
    save(member, profile(scoped, maxInFlight=2), 3)
    request(ME, token=token2, status=401)
    token3 = rotate(member, 4)
    request(green, token=token3, status=404)
    start(token3, agent, conversationId=old["conversationId"], status=404)
    def revoke(_):
        try:
            request(member+"/revoke", dict(expectedVersion=5))
            return True
        except AssertionError as err:
            assert err.args[0][1] == 409
            return False
    with ThreadPoolExecutor(2) as pool:
        assert sum(pool.map(revoke, range(2))) == 1
    request(ME, token=token3, status=401)
    history = json.dumps(request("/admin/access/audit"))
    assert "access.disabled" in history and "access.recalled" in history and "cw8_" not in history
    assert member.split("/")[-1] not in json.dumps(request("/admin/access/audit", token=OTHER))
    print("PASS parent cascade, scope change blocks old runs/events/conversations, concurrent CAS, scoped audit")


if __name__ == "__main__":
    main()
