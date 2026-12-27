"""Loopback-only ticket double. It never touches a real order or logs request headers."""
import json
import os
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = os.environ["CW14_TOKEN"]
items = {}
lock = threading.Lock()


class Tickets(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, payload):
        body = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        with lock:
            if self.path.startswith("/counts/"):
                item = items[self.path.split("/")[2]]
                return self.reply(item["counts"])
            if self.headers.get("Authorization") != "Bearer "+TOKEN:
                return self.send_error(401)
            item = items.get(self.path.split("/")[2])
            if not item:
                return self.send_error(404)
            item["counts"]["read"] += 1
            if "UNKNOWN" in item["receipt"]["ticket"]:
                return self.send_error(503)
            self.reply(item["receipt"])

    def do_POST(self):
        if self.headers.get("Authorization") != "Bearer "+TOKEN:
            return self.send_error(401)
        key = self.path.split("/")[2]
        undo = self.path.endswith("/undo")
        if self.headers.get("Idempotency-Key") != key+(":undo" if undo else ""):
            return self.send_error(400)
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        with lock:
            if undo and key not in items:
                return self.send_error(404)
            item = items.setdefault(key, dict(counts=dict(write=0, undo=0, read=0),
                receipt=dict(id=key, ticket=data["ticket"], version=data["version"], status="APPLIED")))
            counts, receipt = item["counts"], item["receipt"]
            if (data["ticket"], data["version"]) != (receipt["ticket"], receipt["version"]):
                return self.send_error(409)
            counts["undo" if undo else "write"] += 1
            if "REJECT" in data["ticket"]:
                receipt["status"] = "REJECTED"
            elif undo:
                receipt["status"] = "COMPENSATED"
            if any(x in data["ticket"] for x in ("DROP", "UNKNOWN")):
                self.close_connection = True
                return
            self.reply(receipt)


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 18191), Tickets).serve_forever()
