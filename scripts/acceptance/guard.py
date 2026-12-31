"""Single gateway functional rehearsal with an HTTP double, not a Docker isolation test."""
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import production_check as checks


class Box(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if (self.path != "/execute" or self.headers.get("X-Project") != "line-a"
                or not hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + os.environ["CW_BOX_TOKEN"])):
            return self.send_error(403)
        length = int(self.headers["Content-Length"])
        if not 0 < length <= 65536:
            return self.send_error(413)
        request = json.loads(self.rfile.read(length))
        assert request["name"] == "isolate_unique" and request["text"].startswith("BOX14")
        result = "\n".join(dict.fromkeys(request["text"].splitlines())).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(result)))
        self.end_headers()
        self.wfile.write(result)


def verify():
    original = checks.request(checks.GUARD)["config"]
    try:
        model = checks.model("ok")
        chat = checks.app("chat", model, None)
        checks.controls(chat)
        output = checks.sandbox()
        checks.approval(chat)
        checks.request(checks.SCHEDULE + "/job-" + checks.TAG + "?version=3", method="DELETE")
        checks.canary(model)
        for _ in range(70):
            if not checks.request(output.rsplit("/", 1)[0]):
                break
            time.sleep(1)
        checks.request(output, status=404)
        print("PASS expired output inaccessible via HTTP test double")
    finally:
        checks.policy(**original)


if __name__ == "__main__":
    if not __debug__ or os.getenv("CW_FUNCTIONAL_ONLY") != "1" or checks.BASE != "http://127.0.0.1:58900":
        raise SystemExit("Requires isolated local gateway and CW_FUNCTIONAL_ONLY=1")
    with HTTPServer(("127.0.0.1", 58984), Box) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            verify()
        finally:
            server.shutdown()
