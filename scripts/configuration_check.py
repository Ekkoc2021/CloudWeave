"""Disposable lab with deploy/test-resilience.json and model_fixture.py. No external calls."""
from resilience_check import TAG, app, model, policy, request, run
import uuid


def submit(key, text, *, conversation=None, inputs=None, expected=202, idem=None):
    body = dict(message=text, inputs=inputs, conversationId=conversation)
    data = request("/v1/agents/" + key + "/runs", body, status=expected,
                   **{"Idempotency-Key": idem or uuid.uuid4().hex})
    if expected == 202:
        url = "/v1/runs/" + data["runId"]
        request(url + "/events")
        return request(url)
    return data


def main():
    policy_ref = policy("budget")
    chat = model("ok")
    tools = model("no-tool", tools=True)
    providers = request("/admin/models/providers")
    if not next(item["configured"] for item in providers if item["alias"] == "chat"):
        app("no-key", None, policy_ref, expected=400)
        print("PASS empty default credentials reject publication")
    for limit, value in ((1, "MISS"), (100, "HIT")):
        key = app("history" + str(limit), chat, policy_ref, historyTurns=1, limits={"historyChars": limit})
        first = submit(key, "QH73")
        second = submit(key, "HISTORY_CHECK", conversation=first["conversationId"])
        assert second.get("answer") == value, second.get("error")
    print("PASS whole-turn memory includes or drops the same exchange by character budget")
    for limit, code in ((1, "TOOL_LIMIT"), (2, None)):
        key = app("cap" + str(limit), tools, policy_ref, mode="COMPOSED", tools=["current_date"],
                  requiredTools=["current_date"], skill="test", limits={"toolCalls": limit})
        _, frames, _ = run(key, "BUDGET_CHECK", expected="failed" if code else "completed", code=code)
        assert sum(f.get("kind") == "tool" for f in frames) == limit
    print("PASS skill consumes a tool slot, hard cap holds")
    key = app("contract", tools, policy_ref, mode="AGENT", inputNames=["workOrderId"],
              tools=["lookup_ticket"], requiredTools=["lookup_ticket"])
    entry = next(it for it in request("/v1/agents?limit=100")["items"] if it["agentKey"] == key)
    assert entry["requiredInputs"] == ["workOrderId"] and entry["requiredToolCount"] == 1
    idem = uuid.uuid4().hex
    for invalid in (None, {}, {"workOrderId": "a b"}, {"workOrderId": "z"*129}):
        submit(key, "query", inputs=invalid, expected=400, idem=idem)
    assert not any(x["agent"] == key for x in request("/admin/policies/attempts"))
    result = submit(key, "query", inputs={"workOrderId": "WO-21"}, idem=idem)
    # The double never calls the required tool. Admission succeeds, final answer must still be blocked.
    assert result["error"]["code"] == "TOOL_REQUIRED"
    print("PASS invalid inputs cost zero attempts, same idempotency key remains usable")
    for limits in ({"historyChars": 0}, {"historyChars": 12001}, {"toolCalls": 5}, {"toolCalls": 0}):
        spec = dict(name="invalid", mode="CHAT", instructions="test", description="",
                    topK=3, historyTurns=1, timeoutSeconds=10, limits=limits)
        request("/admin/agents/invalid-" + TAG, dict(expectedRevision=0, spec=spec), "PUT", status=400)
    print("PASS budgets cannot exceed platform limits")


if __name__ == "__main__":
    main()
