"""Synthetic loopback only. Use deploy/test-resilience.json and scripts/model_fixture.py."""
import time
import uuid

from evaluation_check import Client, draft, local_environment


def make_suite(client, questions, judge=False):
    spec = draft()
    spec["questions"] = [{"abstain": False, **q} for q in questions]
    if judge:
        spec["policy"]["requiredMetrics"].append("judge")
    return client.call("/suites", spec)["id"]


def submit(client, suite, target, judge=None, status=200):
    data = dict(suiteId=suite, name="isolated live", agentKey=target, priority=1)
    if judge:
        data["judgeKey"] = judge
    return client.call("/jobs", data, key=uuid.uuid4().hex, expect=status)


def wait(client, job, phase="COMPLETED"):
    until = time.monotonic() + 70
    while time.monotonic() < until:
        detail = client.call("/jobs/" + job["id"])
        state = detail["job"]["status"]
        if state == phase:
            return detail
        assert state in ("QUEUED", "RUNNING"), (state, detail["job"]["error"])
        time.sleep(.15)
    raise AssertionError("evaluation timeout")


def main():
    port, tokens = local_environment()
    client = Client(port, tokens[0])
    from resilience_check import TAG, app, model
    from retrieval_check import config, plan, put
    from smoke import request

    primary = model("ok")
    agent = app("target", primary, None)
    judge = app("judge", primary, None)
    cases = [dict(id="q" + str(n), message="synthetic " + str(n), expected=["OK"]) for n in range(3)]
    for invalid_field in ({"expected": [3]}, {"abstain": "false"}, {"badField": True}):
        raw = draft()
        raw["questions"][0].update(invalid_field)
        client.call("/suites", raw, expect=400)
    client.call("/suites", dict(draft(), name="a" * 1048577), expect=413)
    print("PASS 1 MiB input boundary, unknown fields and type coercion")
    suite = make_suite(client, cases, True)
    submit(client, suite, agent, status=400)
    submit(client, suite, agent, agent, status=400)
    job = submit(client, suite, agent, judge)
    # Change the published version while this batch is still active.
    spec = dict(name="modified", mode="CHAT", instructions="New version", description="synthetic test",
                modelRef=primary, historyTurns=0, topK=3, timeoutSeconds=15)
    request("/admin/agents/" + agent, dict(expectedRevision=1, spec=spec), "PUT")
    request("/admin/agents/" + agent + "/publish", dict(revision=2))
    detail = wait(client, job)
    assert detail["report"]["passed"], detail["report"]["alerts"]
    assert len({s["trace"]["runId"] for s in detail["samples"]}) == 3
    for sample in detail["samples"]:
        t = sample["trace"]
        assert t["status"] == "completed" and t["answer"] == "" and not t["contexts"]
        assert next(x for x in sample["metrics"] if x["key"] == "judge")["score"] == .8
        assert request("/v1/runs/" + t["runId"])["releaseId"] == job["releaseId"]
    assert detail["report"]["tokens"] > 0
    print("PASS pinned live runs, metered independent judge, three cases, tokens", detail["report"]["tokens"])

    invalid = make_suite(client, [dict(id="bad", message="bad-grade", expected=["OK"])], True)
    report = wait(client, submit(client, invalid, agent, judge))["report"]
    assert not report["passed"] and any(x["key"] == "judge" and not x["measured"] for x in report["metrics"])
    optional = make_suite(client, [dict(id="bad", message="bad-grade", expected=["OK"])])
    assert not wait(client, submit(client, optional, agent, judge))["report"]["passed"]
    print("PASS malformed judge cannot pass, including opt-in judging")

    kb = "eval-" + TAG
    put(kb, "policy", "INDEX_MARK alpha OK", model("index-only"))
    plan(kb, config("KEYWORD"))
    rag = app("retrieval", primary, None, mode="RAG", knowledgeBase=kb, retrievalRef=kb + "@1")
    dataset = make_suite(client, [dict(id="hit", message="alpha", expected=["OK"], sources=[kb + "/policy"]),
                                  dict(id="reject", message="unfindablezzx", abstain=True)])
    result = wait(client, submit(client, dataset, rag))
    assert result["report"]["passed"], result["report"]["alerts"]
    one, two = result["samples"]
    assert one["trace"]["sources"] == [kb + "/policy"] and not one["trace"]["contexts"]
    assert next(x for x in one["metrics"] if x["key"] == "faithfulness")["score"] == 1
    assert two["trace"]["abstained"] and not two["trace"]["sources"]
    print("PASS original retrieval rank, evidence score and explicit empty-evidence refusal")

    tool = app("tools", model("no-tool", tools=True), None, mode="AGENT",
               skill="Use the clock", tools=["current_date"], requiredTools=["current_date"])
    dataset = make_suite(client, [dict(id="tools", message="BUDGET_CHECK", expected=["OK"],
                                       tools=["load_skill", "current_date"])])
    result = wait(client, submit(client, dataset, tool))
    assert result["samples"][0]["trace"]["tools"] == ["load_skill", "current_date"]
    assert result["report"]["passed"]
    print("PASS tool returns and execution order")

    # Reuse the first suite under another judge release. Absolute scores may be similar,
    # but the paired test must refuse the incompatible grading setup.
    other = app("other", primary, None)
    variant = submit(client, suite, agent, other)
    assert variant["releaseId"] != job["releaseId"]
    assert wait(client, variant)["report"]["passed"]
    client.call("/jobs/" + variant["id"] + "/compare?baseline=" + job["id"], expect=409)
    print("PASS changed target pinned separately, changed judge cannot be paired")

    from evaluation_gate import check, reader
    read = reader("http://127.0.0.1:" + str(port), tokens[0])
    current = submit(client, suite, agent, judge)
    assert wait(client, current)["report"]["passed"]
    args = (read, current["id"], job["id"], suite, current["releaseId"])
    assert not check(*args)
    client.call("/jobs/" + current["id"] + "/review",
                dict(baseline=job["id"], decision="ACCEPT", note="Synthetic fixture test only"))
    assert check(*args)
    assert not check(*args[:-1], job["releaseId"])
    assert not check(read, current["id"], variant["id"], suite, current["releaseId"])
    print("PASS CI blocks a missing review, wrong release and wrong baseline, accepts the reviewed pair")

    slow = app("slow", model("latency"), None)
    pending = submit(client, make_suite(client, cases), slow)
    wait(client, pending, "RUNNING")
    path = "/jobs/" + pending["id"]
    for _ in range(2):
        assert client.call(path + "/cancel", {})["job"]["status"] == "CANCELLED"
    time.sleep(.55)
    assert not client.call(path)["samples"]
    print("PASS in-flight cancellation and idempotent replay")


if __name__ == "__main__":
    main()
