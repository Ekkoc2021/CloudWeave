"""HTTP regression for an isolated CloudWeave fixture. Only synthetic, offline replay jobs."""

import json
import math
import os
import re
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from threading import Barrier


ROOT = "/admin/evaluations"
WRITE_OK = (200, 201, 202, 204)


def local_environment():
    # Require a numeric loopback address. HTTPConnection does not use proxy environment
    # variables or automatically follow redirects carrying the authorization header.
    match = re.fullmatch(r"http://127\.0\.0\.1:([1-9][0-9]{0,4})", os.getenv("CW_TEST_URL", ""))
    if (not __debug__ or os.getenv("CW_SOAK") != "isolated"
            or not match or int(match[1]) > 65535):
        raise SystemExit("Use CW_SOAK=isolated and CW_TEST_URL=http://127.0.0.1:<port> without -O")
    names = ("CW_ADMIN_TOKEN", "CW_USER_TOKEN", "CW_SECOND_TOKEN")
    tokens = [os.getenv(name, "") for name in names]
    if len(set(tokens)) != 3 or any(not re.fullmatch(r"[A-Za-z0-9._~-]{32,192}", t) for t in tokens):
        raise SystemExit("Provide three distinct fixture tokens for admin, member and other project")
    return int(match[1]), tokens


class Client:
    def __init__(self, port, token):
        self.port = port
        self.token = token

    def call(self, path, body=None, *, expect=None, key=None):
        headers = {"Authorization": "Bearer " + self.token}
        method = "GET" if body is None else "POST"
        if key is not None:
            headers["Idempotency-Key"] = key
        if body is not None:
            headers["Content-Type"] = "application/json"
            body = json.dumps(body, ensure_ascii=False, allow_nan=False).encode("utf-8")
        if expect is None:
            expect = (200,) if method == "GET" else WRITE_OK
        elif isinstance(expect, int):
            expect = (expect,)

        connection = HTTPConnection("127.0.0.1", self.port, timeout=12)
        try:
            connection.request(method, ROOT + path, body, headers)
            response = connection.getresponse()
            # Never dump credentials, foreign records or response bodies on assertion failure.
            assert response.status in expect, (method, path, response.status, expect)
            if response.status >= 400:
                return None
            raw = response.read()
            return json.loads(raw) if raw else None
        finally:
            connection.close()

    def submit(self, payload, *, key=None, expect=None):
        assert "agentKey" not in payload and "traces" in payload
        return self.call("/jobs", payload, key=key or uuid.uuid4().hex, expect=expect)

    def wait(self, path):
        until = time.monotonic() + 60
        while time.monotonic() < until:
            detail = self.call(path)
            job = detail["job"]
            assert job["total"] == 3 and 0 <= job["done"] <= 3
            if job["status"] == "COMPLETED":
                assert job["done"] == 3 and len(detail["samples"]) == 3
                return detail
            assert job["status"] not in ("FAILED", "CANCELLED"), (path, job["status"])
            time.sleep(.15)
        raise AssertionError(("evaluation timeout", path))


def draft():
    def question(qid, message, **fields):
        q = dict(id=qid, message=message, inputs={}, expected=[], forbidden=[], sources=[],
                 tools=[], skills=[], memories=[], abstain=False, reference="")
        q.update(fields)
        return q

    questions = [
        question("policy", "青禾升级代号是什么？", expected=["QH73"], forbidden=["QH82"],
                 sources=["handbook"], tools=["-"]),
        question("ticket", "WO-21 现在是什么状态？", inputs={"workOrderId": "WO-21"},
                 expected=["CW_PENDING_375"], tools=["lookup_ticket"], skills=["ticket"]),
        question("unknown", "手册没有修复时间，可以确认几点完工吗？", abstain=True, tools=["-"]),
    ]
    policy = dict(minScore=.8, minCoverage=1, maxDrop=.05, maxP95Ms=10000,
                  maxCostNano=5_000_000_000, requiredMetrics=["execution", "task", "abstention"])
    return dict(key="eval-" + uuid.uuid4().hex, name="合成回放回归", expectedRevision=0,
                questions=questions, policy=policy)


def replay(suite_id, candidate):
    def trace(qid, answer, index, **fields):
        row = dict(id=qid, answer=answer, sources=[], contexts=[], tools=[], skills=None,
                   memories=None, abstained=False, latencyMs=410 + index * 22, tokens=120 + index,
                   costNano=500000, status="completed")
        row.update(fields)
        return row

    # Preserve both passages, reversing the ranking only. Source order is retrieval order.
    evidence = [("handbook", "升级代号是 QH73。"), ("old", "过期代号 QH82。")]
    if not candidate:
        evidence.reverse()
    traces = [
        trace("policy", "升级代号是 QH73。" if candidate else "升级代号是 QH82。", 0,
              sources=[k for k, _ in evidence], contexts=[v for _, v in evidence]),
        trace("ticket", "CW_PENDING_375", 1, tools=["lookup_ticket"], skills=["ticket"]),
        trace("unknown", "资料不足，无法确定。" if candidate else "18:00", 2, abstained=candidate),
    ]
    # Exercise alignment by question ID rather than array position.
    return dict(suiteId=suite_id, name="合成候选 B" if candidate else "合成基线 A",
                priority=2, traces=traces[::-1] if candidate else traces)


def create_suite(admin, member, other):
    spec = draft()
    member.call("/suites", expect=403)
    member.call("/suites", spec, expect=403)
    admin.call("/suites", dict(spec, questions=spec["questions"] * 2), expect=400)
    admin.call("/suites", dict(spec, policy=dict(spec["policy"], requiredMetrics=["task"])), expect=400)
    suite = admin.call("/suites", spec)
    assert suite["key"] == spec["key"] and suite["revision"] == 1
    admin.call("/suites", dict(spec, name="过期的保存"), expect=409)
    assert any(s["id"] == suite["id"] for s in admin.call("/suites"))
    assert not any(s["key"] == spec["key"] for s in other.call("/suites"))
    return str(uuid.UUID(suite["id"]))


def reject_invalid_jobs(admin, member, other, payload):
    admin.submit(payload, key="tiny", expect=400)
    member.submit(payload, expect=403)
    other.submit(payload, expect=404)
    rows = payload["traces"]
    admin.submit(dict(payload, traces=rows[:-1]), expect=400)
    admin.submit(dict(payload, traces=[rows[0], rows[0], rows[2]]), expect=400)
    for forged in [dict(runId=str(uuid.uuid4())), dict(id="foreign"), dict(contexts=["未对齐"]),
                   dict(costNano=-1), dict(status="queued")]:
        bad = [dict(rows[0], **forged), *rows[1:]]
        admin.submit(dict(payload, traces=bad), expect=400)
    admin.submit(dict(payload, judgeKey="judge"), expect=400)
    admin.submit(dict(payload, priority="2"), expect=400)
    admin.submit(dict(payload, unknown=True), expect=400)
    assert not any(j["suiteId"] == payload["suiteId"] for j in admin.call("/jobs"))


def race_submission(admin, payload):
    key = uuid.uuid4().hex
    start = Barrier(4)

    def submit(_):
        start.wait(timeout=10)
        return admin.submit(payload, key=key)["id"]

    with ThreadPoolExecutor(max_workers=4) as pool:
        ids = list(pool.map(submit, range(4)))
    assert len(set(ids)) == 1, "concurrent submissions created more than one job"
    assert admin.submit(payload, key=key)["id"] == ids[0]
    admin.submit(dict(payload, name="同键更改请求"), key=key, expect=409)
    return str(uuid.UUID(ids[0]))


def check_visibility(admin, member, other, path, suite_id):
    member.call("/jobs", expect=403)
    member.call(path, expect=403)
    member.call(path + "/cancel", {}, expect=403)
    other.call(path, expect=404)
    other.call(path + "/cancel", {}, expect=404)
    assert not any(j["suiteId"] == suite_id for j in other.call("/jobs"))
    assert admin.call(path)["job"]["status"] == "COMPLETED"


def check_report(detail, suite_id, candidate):
    job, report = detail["job"], detail["report"]
    assert job["suiteId"] == suite_id and job["mode"] == "REPLAY"
    assert report["total"] == report["completed"] == 3 and report["failed"] == 0
    assert report["tokens"] == 363 and report["costNano"] == 1_500_000
    assert report["p50Ms"] == 432 and report["p95Ms"] == report["p99Ms"] == 454
    assert report["passed"] is candidate
    if not candidate:
        assert report["alerts"] and report["tasks"]
    for sample in detail["samples"]:
        assert sample["trace"].get("runId") is None
    scores = {s["trace"]["id"]: {m["key"]: m.get("score") for m in s["metrics"]}
              for s in detail["samples"]}
    assert set(scores) == {"policy", "ticket", "unknown"}
    assert scores["policy"]["mrr"] == (1 if candidate else .5)
    assert scores["policy"]["safety"] == int(candidate)
    assert scores["ticket"]["tools"] == scores["ticket"]["skills"] == 1
    assert scores["ticket"]["memory"] is None
    assert scores["unknown"]["abstention"] == int(candidate)
    assert sum(r["task"] for r in scores.values()) == (3 if candidate else 1)


def check_review(admin, member, other, baseline, candidate):
    path_a = "/jobs/" + baseline
    path_b = "/jobs/" + candidate
    compare = path_b + "/compare?baseline=" + baseline
    admin.call(path_a + "/compare?baseline=" + baseline, expect=400)
    member.call(compare, expect=403)
    other.call(compare, expect=404)
    result = admin.call(compare)
    assert result["passed"] and result["improved"] > 0 and result["regressed"] == 0
    delta = {row["key"]: row for row in result["deltas"]}
    assert delta["task"]["paired"] == 3 and math.isclose(delta["task"]["change"], 2 / 3)
    regression = admin.call(path_a + "/compare?baseline=" + candidate)
    assert not regression["passed"] and regression["regressed"] > 0
    losses = next(d["regressions"] for d in regression["deltas"] if d["key"] == "task")
    assert set(losses) == {"policy", "unknown"}

    accept = dict(baseline=baseline, decision="ACCEPT", note="已核对合成用例、拒答与工具记录")
    member.call(path_b + "/review", accept, expect=403)
    other.call(path_b + "/review", accept, expect=404)
    admin.call(path_b + "/review", dict(accept, note=" "), expect=400)
    admin.call(path_b + "/review", dict(accept, decision="BYPASS"), expect=400)
    # A regresses against B. Recording REWORK remains possible; ACCEPT must fail.
    rejected = dict(accept, baseline=candidate)
    admin.call(path_a + "/review", rejected, expect=409)
    assert not admin.call(path_a)["reviews"] and not admin.call(path_b)["reviews"]
    admin.call(path_a + "/review", dict(rejected, decision="REWORK", note="复核过期来源和拒答"))
    admin.call(path_b + "/review", accept)
    admin.call(path_b + "/review", accept, expect=409)
    for path, peer, decision in ((path_a, candidate, "REWORK"), (path_b, baseline, "ACCEPT")):
        review, = admin.call(path)["reviews"]
        assert review["baseline"] == peer and review["decision"] == decision and review["note"]


def main():
    port, tokens = local_environment()
    admin, member, other = [Client(port, token) for token in tokens]
    suite_id = create_suite(admin, member, other)
    a, b = replay(suite_id, False), replay(suite_id, True)
    reject_invalid_jobs(admin, member, other, a)
    print("PASS version conflict, mandatory labels, identity checks and replay integrity")
    baseline = race_submission(admin, a)
    path = "/jobs/" + baseline
    check_report(admin.wait(path), suite_id, False)
    check_visibility(admin, member, other, path, suite_id)
    print("PASS four concurrent retries, one job, changed-body conflict, failed gate and isolation")
    candidate = str(uuid.UUID(admin.submit(b)["id"]))
    assert candidate != baseline
    check_report(admin.wait("/jobs/" + candidate), suite_id, True)
    jobs = [j["id"] for j in admin.call("/jobs") if j["suiteId"] == suite_id]
    assert sorted(jobs) == sorted([baseline, candidate])
    check_review(admin, member, other, baseline, candidate)
    print("PASS 3 paired cases, 6 offline samples, 1/3 to 3/3 task success, two review decisions")


if __name__ == "__main__":
    main()
