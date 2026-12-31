"""Route conformance against real Nginx and seven disposable loopback echoes. No application data."""
import argparse
import csv
import http.client
import json
import re
import socket
import subprocess
import tempfile
import threading
import time
from collections import Counter
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from generate import DOMAINS, HERE, ROOT, render

HOST = "127.0.0.1"
TICKET = "synthetic-route-test"
FORGED = ["X-CW-User", "X-CW-Project", "X-CW-Admin", "X-CW-Internal", "X-Forwarded-For",
          "X-Forwarded-User", "X-Seata-Xid", "TX_XID", "XID", "X-Dubbo-Caller", "X-Request-ID"]


def check(ok, message):
    if not ok:
        raise AssertionError(message)


class Probe(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def echo(self):
        data = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.server.count += 1
        if self.path == "/v1/runs/stream/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(b"id: 1\ndata: early\n\n")
            self.wfile.flush()
            if self.server.release.wait(4):
                self.wfile.write(b"id: 2\ndata: final\n\n")
            self.close_connection = True
            return
        body = json.dumps({"uri": self.path, "method": self.command,
                           "payload": data.decode("utf-8"),
                           "headers": {k.lower(): v for k, v in self.headers.items()}}).encode()
        self.send_response(503 if self.path.endswith("/upstream-failure/runs") else 200)
        self.send_header("Connection", "close")
        self.close_connection = True
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Probe-Owner", self.server.domain)
        self.send_header("X-CW-Run-ID", TICKET)
        self.send_header("Set-Cookie", "probe=ok; HttpOnly")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = echo


@contextmanager
def probe(domain):
    with ThreadingHTTPServer((HOST, 0), Probe) as server:
        server.domain, server.count = domain, 0
        server.release = threading.Event()
        worker = threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True)
        worker.start()
        try:
            yield server
        finally:
            server.release.set()
            server.shutdown()
            worker.join(2)


@contextmanager
def gateway(nginx, root, backends):
    routes = (HERE / "routes.conf").read_text(encoding="utf-8")
    check(routes == render(58901), "stale routes.conf")
    with socket.socket() as reservation:
        reservation.bind((HOST, 0))
        port = reservation.getsockname()[1]
    for sub in ("conf", "logs", "temp"):
        (root / sub).mkdir()
    config = (HERE / "nginx.conf").read_text(encoding="utf-8")
    config = config.replace("127.0.0.1:58900", f"{HOST}:{port}")
    for index, owner in enumerate(DOMAINS):
        expected = f"upstream cw_{owner} {{ server {HOST}:{58901 + index};"
        check(routes.count(expected) == 1, f"{owner} port mismatch")
        routes = routes.replace(expected, f"upstream cw_{owner} {{ server {HOST}:{backends[owner].server_port};")
    (root / "conf/nginx.conf").write_bytes(config.encode())
    (root / "conf/routes.conf").write_bytes(routes.encode())
    args = [nginx, "-p", root.as_posix() + "/", "-c", "conf/nginx.conf"]
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    result = subprocess.run(args + ["-t"], cwd=root, capture_output=True, creationflags=flags)
    check(result.returncode == 0, result.stderr.decode(errors="replace"))
    proc = subprocess.Popen(args, cwd=root, creationflags=flags)
    try:
        for _ in range(60):
            check(proc.poll() is None, "Nginx exited before the first request")
            try:
                with socket.create_connection((HOST, port), 0.2):
                    break
            except OSError:
                time.sleep(0.05)
        else:
            raise TimeoutError("Nginx startup timeout")
        yield port
    finally:
        if proc.poll() is None:
            proc.terminate()
            proc.wait(5)


def request(port, method, path, status=200, expected=None):
    client = http.client.HTTPConnection(HOST, port, timeout=5)
    try:
        preserve = {"Authorization": "Bearer " + TICKET, "Last-Event-ID": "12", "Cookie": "probe=ok",
                    "Idempotency-Key": "once", "Content-Type": "application/json", "Accept": "application/json"}
        headers = {**preserve, **{k: "untrusted" for k in FORGED}}
        body = '{"probe":"专线"}' if method in ("POST", "PATCH", "PUT") else ""
        client.request(method, path, body.encode(), headers)
        reply = client.getresponse()
        data = reply.read()
        check(reply.status == status, f"{method} {path} expected {status}, got {reply.status}")
        if status == 302:
            check(reply.getheader("Location") == "/learn/learn.html", "wrong learning redirect")
        if expected is None:
            check(reply.getheader("X-Probe-Owner") is None, "disallowed path reached upstream")
            return
        check(reply.getheader("X-Probe-Owner") == expected, f"{method} {path} expected {expected}")
        check(reply.getheader("X-CW-Run-ID") == TICKET and reply.getheader("Set-Cookie") == "probe=ok; HttpOnly",
              "lost response headers")
        if method == "HEAD":
            check(not data, "HEAD emitted a body")
            return
        seen = json.loads(data)
        check((seen["method"], seen["uri"], seen["payload"]) == (method, path, body), "request changed")
        headers = seen["headers"]
        check(all(headers.get(k.lower()) == v for k, v in preserve.items()), "lost external headers")
        check(all(headers.get(k.lower()) != "untrusted" for k in FORGED), "forged header crossed boundary")
        trace = reply.getheader("X-Request-ID")
        check(trace == headers["x-request-id"] and re.fullmatch("[0-9a-f]{32}", trace), "request id mismatch")
    finally:
        client.close()


def streaming(port, server):
    client = http.client.HTTPConnection(HOST, port, timeout=5)
    try:
        client.request("GET", "/v1/runs/stream/events")
        reply = client.getresponse()
        early = b"id: 1\ndata: early\n\n"
        check(reply.read(len(early)) == early, "missing first SSE event")
        server.release.set()
        check(reply.read() == b"id: 2\ndata: final\n\n", "SSE buffered or truncated")
    finally:
        server.release.set()
        client.close()


def verify(nginx):
    with tempfile.TemporaryDirectory(prefix="cw-edge-") as temp, ExitStack() as stack:
        root = Path(temp).resolve()
        backends = {owner: stack.enter_context(probe(owner)) for owner in DOMAINS}
        with gateway(nginx.resolve(), root, backends) as port:
            counts = Counter()
            with (ROOT / "scripts/migration/ownership.tsv").open(encoding="utf-8-sig") as rows:
                for row in csv.DictReader(rows, delimiter="\t"):
                    if not re.match(r"^[A-Z]+ /", row["resource"]):
                        continue
                    method, path = row["resource"].split(" ", 1)
                    path = re.sub(r"\{[^}]+}", "learn.html" if path.startswith("/learn/") else "sample-1", path)
                    request(port, method, path + "?test=" + TICKET, expected=row["owner"])
                    counts[row["owner"]] += 1
            pages = ["/", "/apps/line-ticket", "/invoke.mjs"]
            pages += ["/" + p.name for p in (ROOT / "web").iterdir() if p.suffix in {".js", ".css", ".html"}]
            for path in pages:
                request(port, "GET", path, expected="studio")
            request(port, "HEAD", "/identity/status", expected="iam")
            request(port, "GET", "/learn", 302)
            request(port, "GET", "/learn/", 302)
            blocked = [("GET", "/actuator/health", 404), ("GET", "/identity/unknown", 404),
                       ("GET", "/v1/agents/user/runs", 404), ("POST", "/learn", 404),
                       ("GET", "/IDENTITY/status", 404), ("GET", "/assets.js", 404),
                       ("GET", "/v1/agents/x%2fy/contract", 400),
                       ("GET", "/v1//agents", 400), ("GET", "/v1/agents/../agents", 400)]
            for method, path, status in blocked:
                request(port, method, path, status)
            runtime = backends["runtime"]
            before = runtime.count
            request(port, "POST", "/v1/agents/upstream-failure/runs", 503, "runtime")
            check(runtime.count - before == 1, "unexpected retry after a failed write")
            streaming(port, runtime)
        access = (root / "logs/results.log").read_text(encoding="utf-8")
        check(all(token not in access for token in [TICKET, "sample-1", "line-ticket", "untrusted"]),
              "sensitive data in default access log")
        return dict(scope="loopback nginx and seven synthetic upstreams", routes=sum(counts.values()),
                    owners=dict(sorted(counts.items())), web=len(pages), learningRedirects=2,
                    refused=len(blocked), head=True, sseBeforeCompletion=True,
                    retryAfterWriteFailure=False, requestAndResponseHeaders=True,
                    accessLogScrubbed=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("nginx", type=Path, help="Path to an installed Nginx binary")
    result = verify(parser.parse_args().nginx)
    print(json.dumps(result, indent=2))
