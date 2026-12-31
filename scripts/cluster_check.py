"""Bounded correctness checks. Only use with an isolated project and the local 'lab' chat fixture."""
import json
import os
import re
import time
import uuid
from http.client import HTTPConnection, HTTPSConnection
from urllib.parse import urlsplit

from evaluation_check import draft, replay


class Checks:
    def __init__(self, connect, token, other):
        self.connect = connect
        self.token = token
        self.other = other
        self.tag = uuid.uuid4().hex[:10]

    def request(self, path, body=None, method=None, expected=(200,), other=False, **extra):
        connection = self.connect()
        headers = {"Authorization": "Bearer " + (self.other if other else self.token),
                   "Content-Type": "application/json", **extra}
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode()
        try:
            connection.request(method or ("POST" if body is not None else "GET"), path, body, headers)
            response = connection.getresponse()
            raw = response.read()
            if response.status not in expected:
                raise AssertionError((path, response.status, response.getheader("X-Request-ID")))
            if response.getheader("Content-Type", "").startswith("text/event-stream"):
                return [json.loads(x[5:]) for x in raw.splitlines() if x.startswith(b"data:")]
            return json.loads(raw) if raw and response.status < 400 else None
        finally:
            connection.close()

    def evaluate(self):
        path = "/admin/evaluations"
        suite = self.request(path + "/suites", draft(), expected=(200, 201))
        data = replay(suite["id"], True)
        opts = {"Idempotency-Key": uuid.uuid4().hex}
        job = self.request(path + "/jobs", data, expected=(200, 202), **opts)["id"]
        again = self.request(path + "/jobs", data, expected=(200, 202), **opts)["id"]
        assert job == again
        url = path + "/jobs/" + job
        self.request(url, expected=(404,), other=True)
        for _ in range(60):
            state = self.request(url)["job"]
            if state["status"] == "COMPLETED":
                assert state["done"] == state["total"] and state["done"] > 0
                return job, state["done"]
            assert state["status"] not in ("FAILED", "CANCELLED")
            time.sleep(0.5)
        raise TimeoutError("Evaluation queue did not advance")

    def publish(self):
        model = "lab-" + self.tag
        cfg = dict(name="lab", provider="lab", model="ok", kind="CHAT",
                   tools=False, streaming=False, maxTokens=256)
        self.request("/admin/models/" + model,
                     dict(expectedRevision=0, enabled=True, config=cfg), "PUT")
        agent = "desk-" + self.tag
        path = "/admin/agents/" + agent
        spec = dict(name="专线演练", mode="CHAT", instructions="Answer briefly.",
                    description="synthetic", modelRef=model + "@1", historyTurns=0,
                    topK=3, timeoutSeconds=30)
        self.request(path, dict(expectedRevision=0, spec=spec), "PUT")
        self.request(path + "/publish", dict(revision=1, expectedDeploymentVersion=0))
        return agent

    def chat(self, agent):
        path = "/v1/agents/" + agent + "/runs"
        params = dict(message="合成工单测试")
        key = {"Idempotency-Key": uuid.uuid4().hex}
        first = self.request(path, params, expected=(202,), **key)["runId"]
        assert self.request(path, params, expected=(202,), **key)["runId"] == first
        run = "/v1/runs/" + first
        self.request(run, expected=(404,), other=True)
        events = self.request(run + "/events")
        rest = self.request(run + "/events", **{"Last-Event-ID": "1"})
        assert len(events) > 1 and events[1:] == rest
        result = self.request(run)
        assert result["status"] == "completed" and result["answer"] == "OK [1]"
        return first, len(events)


def main():
    target = urlsplit(os.environ["CW_TEST_URL"])
    if not __debug__ or os.getenv("CW_SOAK") != "isolated" or target.path not in ("", "/"):
        raise SystemExit("Requires a disposable isolated cluster and assertions enabled")
    if target.scheme == "https" and target.hostname and not target.username:
        connect = lambda: HTTPSConnection(target.hostname, target.port, timeout=45)
    elif re.fullmatch(r"http://127\.0\.0\.1:\d+", target.geturl()):
        connect = lambda: HTTPConnection(target.hostname, target.port, timeout=45)
    else:
        raise SystemExit("Use a loopback or trusted TLS gateway")
    check = Checks(connect, os.environ["CW_ADMIN_TOKEN"], os.environ["CW_SECOND_TOKEN"])
    print("evaluation", check.evaluate())
    print("chat", check.chat(check.publish()))


if __name__ == "__main__":
    main()
