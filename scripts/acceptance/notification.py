"""Isolated line-a webhook exercise. Local sink intentionally fails the first delivery."""
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import sys
from threading import Thread
import time
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from evaluation_check import local_environment
from smoke import request, VIEWER
from resilience_check import model, app
from tool_approval_check import message, change, decide

DELIVERIES = "/v1/inbox/messages/deliveries"


class Sink(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != "/notify" or not hmac.compare_digest(
                self.headers.get("Authorization", ""), self.server.auth):
            return self.send_error(403)
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 < size <= 65536:
            return self.send_error(413)
        value = json.loads(self.rfile.read(size))
        identifier = self.headers.get("Idempotency-Key")
        if not identifier or "WO-21" in str(value):
            return self.send_error(400)
        self.server.observed.append(identifier)
        self.send_response(204 if self.server.allow else 503)
        self.end_headers()


def exercise(server):
    assert request(DELIVERIES)["enabled"]
    assert request("/admin/inbox/policy")["enabled"], "Configure two isolated duty accounts first"
    agent = app("alert", model("no-tool", tools=True), None, mode="AGENT", tools=["lookup_ticket"],
                requiredTools=["lookup_ticket"], inputNames=["workOrderId"])
    request("/admin/agents/" + agent + "/tool-policy", change(0, "SINGLE"), "PUT")
    ticket = request("/v1/agents/" + agent + "/tool-approvals", message(),
                     **{"Idempotency-Key": uuid.uuid4().hex})
    ref = "TOOL:" + ticket["id"]
    try:
        for _ in range(45):
            match = next((item for item in request(DELIVERIES)["items"] if item["ref"] == ref), None)
            if match:
                break
            time.sleep(.5)
        assert match and server.observed, "Expected failed delivery from local sink"
        retry = DELIVERIES + "/" + str(match["id"]) + "/retry"
        body = dict(attempts=match["attempts"])
        request(retry, body, token=VIEWER, status=403)
        request(retry, dict(attempts=match["attempts"] + 1), status=409)
        previous = set(server.observed)
        server.allow = True
        assert request(retry, body)["updated"] == 1
        request(retry, body, status=409)
        for _ in range(45):
            if any(server.observed.count(key) == 2 for key in previous):
                break
            time.sleep(.5)
        assert any(server.observed.count(key) == 2 for key in previous)
        assert all(row["id"] != match["id"] for row in request(DELIVERIES)["items"])
        print("PASS 503, DEAD, viewer and stale retries denied, owner redrive with same event id")
    finally:
        server.allow = True
        decide(ticket, os.environ["CW_REVIEW_TOKEN"], action="REJECT")


if __name__ == "__main__":
    local_environment()
    secret = os.environ["CW_LOCAL_WEBHOOK"]
    assert len(secret) >= 32 and os.getenv("CW_LINE_LAB") == "synthetic"
    with HTTPServer(("127.0.0.1", 58985), Sink) as server:
        server.auth = "Bearer " + secret
        server.observed = []
        server.allow = False
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            exercise(server)
        finally:
            server.shutdown()
