"""Functional reverse-proxy check. Only ephemeral IPv4 loopback servers are involved."""

from argparse import ArgumentParser
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import json
import socket
import subprocess
import tempfile
from threading import Event, Thread
import time
import uuid


HOST = "127.0.0.1"
INVOKE = "/v1/agents/line/invoke?stream=false"
EVENTS = "/v1/runs/00000000-0000-0000-0000-000000000086/events"
FIRST = "id: 2\nevent: step\ndata: 查询合同\n\n".encode()
FINAL = "id: 3\nevent: answer\ndata: 修复目标为4小时\n\n".encode()
FLAGS = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def require(condition, detail):
    if not condition:
        raise AssertionError(detail)


class Probe(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass  # Do not log headers or payloads.

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.server.writes.append((self.path, self.headers, body))
        if len(self.server.writes) == 2:
            # Simulate a write committed just before the connection broke.
            self.close_connection = True
            return
        self.send_response(202)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        self.server.reads.append((self.path, self.headers))
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(FIRST)
        self.wfile.flush()
        # The client must observe and acknowledge this frame before the second is sent.
        if self.server.release.wait(timeout=8):
            self.wfile.write(FINAL)
            self.wfile.flush()
        self.close_connection = True


@contextmanager
def upstream():
    with ThreadingHTTPServer((HOST, 0), Probe) as server:
        server.writes, server.reads, server.release = [], [], Event()
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            yield server
        finally:
            server.release.set()
            server.shutdown()
            worker.join(timeout=2)


@contextmanager
def gateway(executable, primary, backup):
    with tempfile.TemporaryDirectory(prefix="cw-nginx-") as folder:
        root = Path(folder).resolve()  # Expand Windows 8.3 aliases before passing the prefix.
        (root / "logs").mkdir()
        (root / "temp").mkdir()  # Windows builds expect this parent to exist.
        with socket.socket() as reserved:
            reserved.bind((HOST, 0))
            port = reserved.getsockname()[1]
        template = Path(__file__).with_name("nginx.conf.in").read_text(encoding="utf8")
        config = template.replace("@PRIMARY@", str(primary)).replace("@BACKUP@", str(backup))
        (root / "probe.conf").write_text(config.replace("@EDGE@", str(port)), encoding="utf8")
        command = [str(executable), "-p", root.as_posix() + "/", "-c", "probe.conf"]
        check = subprocess.run([*command, "-t"], cwd=root, creationflags=FLAGS,
                               capture_output=True, timeout=10)
        require(check.returncode == 0, check.stderr.decode(errors="replace"))
        with subprocess.Popen(command, cwd=root, creationflags=FLAGS) as process:
            try:
                deadline = time.monotonic() + 10
                while True:
                    require(process.poll() is None, "nginx startup failed")
                    try:
                        with socket.create_connection((HOST, port), 0.25):
                            break
                    except OSError:
                        if time.monotonic() > deadline:
                            raise TimeoutError("nginx listener not ready")
                        time.sleep(0.05)
                yield port
            finally:
                # master_process off + daemon off makes this the only process we own.
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()


def exercise(port, primary, backup):
    message = json.dumps({"message": "东区金标修复目标？"}, ensure_ascii=False).encode()
    headers = {
        "Content-Type": "application/json",
        "Authorization": "Bearer " + uuid.uuid4().hex,
        "Idempotency-Key": uuid.uuid4().hex,
        "X-Request-ID": "external",
        "X-Seata-Xid": "external",
        "XID": "external",
        "TX_XID": "external",
        "TX-XID": "external",
        "X-CW-Project": "external",
    }
    connection = HTTPConnection(HOST, port, timeout=5)
    try:
        connection.request("POST", INVOKE, message, headers)
        response = connection.getresponse()
        require(response.status == 202, "POST failed")
        response.read()
        [(path, received, payload)] = primary.writes
        require(path == INVOKE and payload == message, "changed path, query or JSON")
        for name in ("Authorization", "Content-Type", "Idempotency-Key"):
            require(received.get(name) == headers[name], "lost " + name)
        for name in ("X-Seata-Xid", "XID", "TX_XID", "TX-XID", "X-CW-Project"):
            require(name not in received, "forwarded untrusted " + name)
        trace = response.getheader("X-Request-ID")
        require(trace and trace != "external" and received.get("X-Request-ID") == trace,
                "request ID must be generated at ingress")
        print("PASS JSON POST + query, Authorization, Idempotency-Key, request ID, XID isolation")

        connection.request("GET", EVENTS, headers={"Last-Event-ID": "1", "Accept": "text/event-stream"})
        response = connection.getresponse()
        require(response.status == 200 and response.getheader("Content-Type") == "text/event-stream",
                "stream headers")
        require(response.read(len(FIRST)) == FIRST, "first frame lost or buffered")
        primary.release.set()
        require(response.read() == FINAL, "incorrect final frame or extra content")
        [(path, received)] = primary.reads
        require(path == EVENTS and received.get("Last-Event-ID") == "1", "lost resume cursor")
        print("PASS SSE first frame before release, terminal frame, Last-Event-ID")

        headers["Idempotency-Key"] = uuid.uuid4().hex
        connection.request("POST", INVOKE, message, headers)
        response = connection.getresponse()
        require(response.status == 502, "expected upstream disconnect to surface as 502")
        response.read()
        require(len(primary.writes) == 2 and not backup.writes and not backup.reads,
                "unexpected replay or backup traffic")
        require(primary.writes[-1][1]["Idempotency-Key"] == headers["Idempotency-Key"],
                "faulted write was not received")
        print("PASS upstream disconnect after POST, 502 returned, no replay")
    finally:
        connection.close()


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("nginx", type=Path, help="path to a verified nginx executable")
    binary = parser.parse_args().nginx.resolve(strict=True)
    version = subprocess.run([str(binary), "-v"], creationflags=FLAGS, check=True,
                             capture_output=True, timeout=10)
    print(version.stderr.decode(errors="replace").strip())
    with upstream() as main, upstream() as spare:
        with gateway(binary, main.server_port, spare.server_port) as edge:
            exercise(edge, main, spare)
