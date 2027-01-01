"""Small deterministic checks for a dedicated loopback fixture. Never accept a remote URL or real credentials."""
import json
import os
import sys
import uuid
from http.client import HTTPConnection
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from cluster_check import Checks

POOL = "/admin/models/capacity/pool"


def local(port=58900):
    return Checks(lambda: HTTPConnection("127.0.0.1", port, timeout=75),
                  os.environ["CW_ADMIN_TOKEN"], os.environ["CW_SECOND_TOKEN"])


def publish(api):
    name = "pool-" + api.tag
    cfg = dict(name="合成凭证池", provider="pool-lab", model="ok", kind="CHAT",
               tools=False, streaming=False, maxTokens=128)
    api.request("/admin/models/" + name, dict(expectedRevision=0, enabled=True, config=cfg), "PUT")
    path = "/admin/agents/" + name
    spec = dict(name="合成专线容量演练", description="synthetic", mode="CHAT", instructions="Answer briefly.",
                modelRef=name + "@1", historyTurns=0, topK=3, timeoutSeconds=45)
    api.request(path, dict(expectedRevision=0, spec=spec), "PUT")
    api.request(path + "/publish", dict(revision=1, expectedDeploymentVersion=0))
    return name


def check_masked(snapshot):
    assert all(set(item) == {"id", "group", "weight", "enabled"} for item in snapshot["entries"])
    assert "fixture-only" not in json.dumps(snapshot)
    assert {g["id"] for g in snapshot["groups"]} == {"lab131"}


def recover(api):
    # Simulate an upstream 503 and ensure cooling on the next attempt does not mask the policy.
    primary = "fail-" + api.tag
    backup = "spare-" + api.tag
    for key, alias, name in [(primary, "pool-lab", "always-down"), (backup, "lab", "ok")]:
        cfg = dict(name=key, provider=alias, model=name, kind="CHAT", tools=False, streaming=False, maxTokens=128)
        api.request("/admin/models/" + key, dict(expectedRevision=0, enabled=True, config=cfg), "PUT")
    policy = dict(name=primary, attempts=2, backoffMs=20, maxWaitMs=200, threshold=0, cooldownSeconds=3,
                  retryOn=["SERVER"], fallbacks=[backup + "@1"], keywordFallback=False)
    api.request("/admin/policies/" + primary, dict(expectedRevision=0, enabled=True, config=policy), "PUT")
    spec = dict(name=primary, description="synthetic", mode="CHAT", instructions="Answer briefly.",
                modelRef=primary + "@1", policyRef=primary + "@1", historyTurns=0, topK=3, timeoutSeconds=45)
    path = "/admin/agents/" + primary
    api.request(path, dict(expectedRevision=0, spec=spec), "PUT")
    api.request(path + "/publish", dict(revision=1, expectedDeploymentVersion=0))
    number, _ = api.chat(primary)
    outcomes = [a["outcome"] for a in api.request("/admin/policies/attempts?runId=" + number)][::-1]
    assert outcomes == ["MODEL_SERVER", "MODEL_POOL_COOLING", "OK"], outcomes
    usage = api.request("/v1/runs/" + number + "/trace")["usage"]
    assert len(usage) == 3 and usage[1]["basis"] == "NONE" and usage[2]["basis"] == "REPORTED"
    print("PASS upstream 503, shared cooldown skipped without charge, policy fallback OK", flush=True)


def exercise():
    if (not __debug__ or os.getenv("CW_SOAK") != "isolated" or os.getenv("CW_REHEARSAL_DB") != "cw_schema_118a"
            or os.getenv("CW_TEST_URL") != "http://127.0.0.1:58900" or os.getenv("CW_FUNCTIONAL_ONLY") != "1"):
        raise SystemExit("Only the disposable 131 loopback rehearsal is supported")
    api = local()
    assert api.request("/v1/me")["project"] == "line-a"
    before = api.request(POOL)
    check_masked(before)
    if before["entries"]:
        raise SystemExit("Refusing to replace a nonempty pool")
    user = Checks(api.connect, os.environ["CW_USER_TOKEN"], api.other)
    user.request(POOL, expected=(403,))
    user.request(POOL, {"revision": before["revision"], "entries": [], "strategy": "PRIORITY"}, "PUT", (403,))
    foreign = api.request(POOL, other=True)
    assert not foreign["groups"] and not foreign["entries"]
    print("PASS owner access, member read/write denied, foreign project isolation", flush=True)
    rev = before["revision"]

    def update(entries, strategy="PRIORITY"):
        nonlocal rev
        result = api.request(POOL, dict(revision=rev, entries=entries, strategy=strategy), "PUT")
        rev += 1
        assert result["revision"] == rev
        check_masked(result)
        return result

    def slot(slot_id, weight, secret, enabled=True):
        return dict(id=slot_id, weight=weight, secret=secret, enabled=enabled, group="lab131")

    try:
        saved = update([slot("test-old", 100, "fixture-rejected"), slot("test-new", 50, "fixture-only")])
        api.request(POOL, dict(revision=rev-1, entries=[], strategy="PRIORITY"), "PUT", (409,))
        assert saved == api.request(POOL)
        print("PASS masked snapshot and stale version rejected", flush=True)
        agent = publish(api)

        def failure(code):
            number = api.request("/v1/agents/" + agent + "/runs", dict(message="合成故障验收"),
                                 expected=(202,), **{"Idempotency-Key": uuid.uuid4().hex})["runId"]
            path = "/v1/runs/" + number
            events = api.request(path + "/events")
            result = api.request(path)
            assert result["status"] == "failed" and not result.get("answer"), result.get("status")
            assert result["error"]["code"] == code, result["error"]["code"]
            assert events[-1]["type"] == "run.failed"
            return api.request(path + "/trace")["usage"]

        failure("MODEL_AUTH")
        _, frames = api.chat(agent)
        print("PASS bad key isolated, next run completed, SSE replay, idempotency", frames, flush=True)
        update([slot("test-old", 100, "fixture-only")])
        api.chat(agent)
        update([slot("test-old", 100, "", False)])
        bill = failure("MODEL_POOL_EMPTY")
        assert len(bill) == 1 and bill[0]["basis"] == "NONE" and bill[0]["outcome"] == "REJECTED"
        assert bill[0]["input_tokens"] == bill[0]["output_tokens"] == 0
        print("PASS rotated credential, disabled pool rejected, zero unissued usage", flush=True)
        update([slot("test-old", 100, "")], "LEAST_BUSY")
        api.chat(agent)
        print("PASS re-enabled credential without resending key", flush=True)
        recover(api)
    finally:
        if rev > before["revision"]:
            update([], before["strategy"])
            print("PASS original empty active pool restored", flush=True)


if __name__ == "__main__":
    exercise()
