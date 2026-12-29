"""Metered synthetic evaluation. Requires isolated fixture and cw.evaluation.probes-enabled."""
import argparse
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

from evaluation_blind import QUESTION, isolated_agent
from evaluation_check import Client, local_environment
from evaluation_live import make_suite, wait


def launch(admin, data):
    start = time.perf_counter()
    key = uuid.uuid4().hex
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _: admin.call("/probes", data, key=key), range(2)))
    assert results[0] == results[1]
    ticket = results[0]
    admin.call("/probes", dict(data, judgeKey="other"), key=key, expect=409)
    for _ in range(465):
        row = admin.call("/probes/" + ticket["id"])
        if row["status"] not in ("QUEUED", "RUNNING"):
            break
        time.sleep(.2)
    assert row["advisoryOnly"] and all(row[k] == v for k, v in ticket.items())
    print(data["kind"], row["status"], "elapsed_ms", round((time.perf_counter()-start)*1000),
          "metrics", (row.get("assessment") or {}).get("metrics"))
    return row


def replay(admin, case, message, answer, contexts, reference, target):
    q = dict(id=case, message=message, expected=[target], reference=reference)
    trace = dict(id=case, answer=answer, status="completed", latencyMs=50,
                 tokens=8, costNano=100, abstained=False, contexts=contexts,
                 sources=[f'policy-{i}' for i in range(len(contexts))])
    job = admin.submit(dict(suiteId=make_suite(admin, [q]), name="synthetic work order",
                            priority=0, traces=[trace]))
    return wait(admin, job)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--allow-paid-synthetic", action="store_true")
    args = parser.parse_args()
    port, tokens = local_environment()
    admin, member, other = [Client(port, token) for token in tokens]
    member.call("/probes/modules", expect=403)
    modules = {m["kind"]: m["example"] for m in admin.call("/probes/modules")}
    assert "SEMANTIC" in modules
    judge = isolated_agent("probe49", args.allow_paid_synthetic)
    data = dict(judgeKey=judge, kind="SEMANTIC", jobs=[], consent=True, input=modules["SEMANTIC"])
    post = lambda obj, status: admin.call("/probes", obj, key=uuid.uuid4().hex, expect=status)
    post(dict(data, consent=False), 400)
    post(dict(data, input=dict(data["input"], extra=True)), 400)
    post(dict(data, input=dict(data["input"], noiseBelow="3")), 400)
    post(dict(data, jobs=[str(uuid.uuid4())]*2), 400)
    row = launch(admin, data)
    assert row["status"] == "DONE" and row["assessment"]["passed"]
    for who, status in [(member, 403), (other, 404)]:
        who.call("/probes/" + row["id"], expect=status)
    assert any(x["id"] == row["id"] for x in admin.call("/probes"))
    if not args.allow_paid_synthetic:
        for question in ("duplicate", "fabricated"):
            row = launch(admin, dict(data, input=dict(data["input"], question=question)))
            assert row["status"] == "INVALID_OUTPUT" and not row.get("assessment")
    x = data["input"]
    # Contradiction on both the cited evidence and the independent reference.
    answer = "东区修复时限为48小时，免收上门费。" if args.allow_paid_synthetic else x["answer"]
    source = replay(admin, "policy", x["question"], answer, x["contexts"], x["reference"], "24小时")
    job = source["job"]["id"]
    post(dict(data, jobs=[job]), 400)
    settings = {k: x[k] for k in ["minFaithfulness", "minContext", "noiseBelow", "maxNoise"]}
    row = launch(admin, dict(data, jobs=[job], input=dict(settings, caseId="policy")))
    assert row["status"] == "DONE" and row["assessment"]["passed"] != args.allow_paid_synthetic
    assert admin.call("/jobs/" + job) == source
    print("semantic idempotency, authorization, evidence and immutable source passed")
    if "ATTRIBUTION" in modules:
        source = replay(admin, "wo-a", QUESTION, "已完结", [], "受理中", "受理中")
        job = source["job"]["id"]
        attr = dict(data, kind="ATTRIBUTION", jobs=[job], input=modules["ATTRIBUTION"])
        post(dict(attr, jobs=[]), 400)
        post(dict(attr, input=dict(attr["input"], maxCases=9)), 400)
        row = launch(admin, attr)
        assert row["status"] == "DONE" and row["assessment"]["metrics"]["manual"] == 1
        assert admin.call("/jobs/" + job) == source
        print("attribution ambiguous task referred; original review unchanged")


if __name__ == "__main__":
    main()
