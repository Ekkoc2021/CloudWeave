"""Personal-memory contract test. Requires a disposable deployment with model_fixture."""
import concurrent.futures
from functools import cache

from memory_check import settings, template, turn, trace, forget
from access_check import TAG, MEMBERS, scope, save, profile, rotate
from resilience_check import app, model as register_model

from smoke import request

model = cache(register_model)


def prepare():
    key = "pins-"+TAG
    options = dict(capacity=2, topK=2, tokens=100, days=7, preferences=True)
    for bad in [dict(minTerms=9), dict(days=15), dict(capacity=1), dict(topK=7), dict(tokens=31)]:
        template(key, settings("WINDOW", personal={**options, **bad}), status=400)
    template(key, settings("SHADOW", personal=options), status=400)
    template(key, settings("WINDOW", personal=options))
    agent = app("personal", model("ok"), None, memoryRef=key+"@1", historyTurns=1, timeoutSeconds=35)

    def person(name):
        path = MEMBERS+"/"+name+"-"+TAG
        save(path, profile(scope([agent])))
        return rotate(path)
    return agent, person("alice"), person("bob")


def check():
    key, alice, bob = prepare()
    base = "/v1/agents/"+key+"/memories"
    request(base, status=403)
    text = "偏好 CWM101"
    first = turn(key, text, token=alice)
    assert turn(key, "MEMORY_READ", token=alice)["answer"] == "NONE"
    pin = dict(question=text, sourceRun=first["runId"], expectedRevision=0, kind="PREFERENCE", confirm=True)
    path = base+"/format"
    request(path, pin, "PUT", token=bob, status=404)
    request(path, dict(pin, confirm=False), "PUT", token=alice, status=400)
    request(path, dict(pin, question="伪造"), "PUT", token=alice, status=404)
    request(path, dict(pin, question="密码=demo"), "PUT", token=alice, status=400)

    def attempt(_):
        try:
            return request(path, pin, "PUT", token=alice)
        except AssertionError as error:
            assert error.args[0][1] == 409, error
            return None
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        active, = filter(None, pool.map(attempt, range(4)))
    assert active["revision"] == 1 and not request(base, token=bob)["entries"]
    assert turn(key, "MEMORY_READ", token=bob)["answer"] == "NONE"
    answer = turn(key, "MEMORY_READ", token=alice)
    assert answer["answer"] == "CWM101", answer["answer"]
    assert trace(answer, token=alice)["personalCount"] == 1
    later = turn(key, "MEMORY_READ", answer, token=alice)
    print("PASS profile validation, exact input consent, owner isolation, four-way insert, other-session preference")

    correction = "偏好 CWM202"
    second = turn(key, correction, token=alice)
    replace = dict(pin, question=correction, sourceRun=second["runId"],
                   expectedId=active["id"], expectedRevision=1)
    revised = request(path, replace, "PUT", token=alice)
    assert revised["revision"] == 2
    # The correction run used the superseded preference, so it is no longer readable.
    request(path, replace, "PUT", token=alice, status=404)
    for old in (answer, later):
        for suffix in ("", "/events", "/context"):
            request("/v1/runs/"+old["runId"]+suffix, token=alice, status=404)
    assert turn(key, "MEMORY_READ", token=alice)["answer"] == "CWM202"
    text = "专线维护 CWM303"
    incident = turn(key, text, token=alice)
    event = dict(pin, kind="EPISODE", question=text, sourceRun=incident["runId"])
    request(base+"/repair", event, "PUT", token=alice)
    request(base+"/full", pin, "PUT", token=alice, status=409)
    match = turn(key, "MEMORY_READ 专线", token=alice)
    assert match["answer"] == "CWM202,CWM303", match["answer"]
    assert turn(key, "MEMORY_READ", token=alice)["answer"] == "CWM202"
    print("PASS correction, stale revision, descendant results/SSE/context, capacity, topical recall")

    deletion = "/v1/memories/"+revised["id"]+"?revision=2"
    request(deletion, method="DELETE", token=bob, status=404)
    request(deletion, method="DELETE", token=alice, status=204)
    trace(match, token=alice, status=404)
    assert turn(key, "MEMORY_READ 专线", token=alice)["answer"] == "CWM303"
    forget(incident, token=alice)
    assert not request(base, token=alice)["entries"]
    assert turn(key, "MEMORY_READ 专线", token=alice)["answer"] == "NONE"
    fresh = request(path, pin, "PUT", token=alice)
    assert fresh["revision"] == 1 and fresh["id"] != active["id"]
    last = turn(key, correction, token=alice)
    request(path, dict(replace, sourceRun=last["runId"]), "PUT", token=alice, status=409)
    print("PASS delete/re-create ABA guard")
    print("PASS revocation, source erasure, no residual recall")


def withdrawal():
    from retrieval_check import config, plan, put
    kb = "proof-"+TAG
    vector = model("index-only")
    put(kb, "alpha", "INDEX_MARK alpha", vector)
    put(kb, "beta", "INDEX_MARK beta", vector)
    plan(kb, config("KEYWORD"))
    pin = dict(capacity=4, topK=1, tokens=120, days=1, preferences=True)
    template(kb, settings("WINDOW", personal=pin))
    agent = app("proof", model("ok"), None, mode="COMPOSED", knowledgeBase=kb, topK=1,
                retrievalRef=kb+"@1", memoryRef=kb+"@1", historyTurns=3, timeoutSeconds=35)
    path = MEMBERS+"/proof-"+TAG
    save(path, profile(scope([agent], [kb+"/alpha", kb+"/beta"])))
    member = rotate(path)
    one = turn(agent, "alpha", token=member)
    assert one["citations"]
    base = "/v1/agents/"+agent+"/memories"
    request(base+"/choice", dict(kind="PREFERENCE", sourceRun=one["runId"], question="alpha",
            expectedRevision=0, confirm=True), "PUT", token=member)
    two = turn(agent, "beta", token=member)
    assert trace(two, token=member)["personalCount"] == 1
    request("/admin/knowledge-bases/"+kb+"/documents/alpha?revision=1", method="DELETE", status=204)
    trace(two, token=member, status=404)
    assert request(base, token=member)["entries"][0].get("question") is None
    assert trace(turn(agent, "beta", token=member), token=member)["personalCount"] == 0
    other = rotate(path, 2)
    assert not request(base, token=other)["entries"]
    request(base, token=member, status=401)
    print("PASS document withdrawal masks entry, revokes dependent answer, excludes recall and fences rotated grant")


def expiry(expire_one):
    """Optional isolated lab hook. expire_one may backdate only the provided synthetic row."""
    agent, token, _ = prepare()
    base = "/v1/agents/"+agent+"/memories"
    text = "偏好 CWM401"
    first = turn(agent, text, token=token)
    change = dict(question=text, sourceRun=first["runId"], expectedRevision=0,
                  kind="PREFERENCE", confirm=True)
    entry = request(base+"/expiry", change, "PUT", token=token)
    answer = turn(agent, "MEMORY_READ", token=token)
    assert answer["answer"] == "CWM401"
    expire_one(entry["id"])
    assert not request(base, token=token)["entries"]
    trace(answer, token=token, status=404)
    assert turn(agent, "MEMORY_READ", token=token)["answer"] == "NONE"
    renewed = request(base+"/expiry", change, "PUT", token=token)
    assert renewed["id"] != entry["id"]
    print("PASS expired before cleanup, previous answer blocked, slot reusable")


if __name__ == "__main__":
    check()
    withdrawal()
