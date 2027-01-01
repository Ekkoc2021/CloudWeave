"""Optional real Nginx check on ephemeral loopback ports, without an application or credentials."""
import argparse
from contextlib import ExitStack
import http.client
import http.server
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
from unittest.mock import patch

import run
import local_replicas


class Probe(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write(str(self.server.server_port).encode("ascii"))

    def log_message(self, *args):
        pass


def request(port):
    client = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        client.request("GET", "/admin/instance")
        response = client.getresponse()
        run.require(response.status == 200, "Nginx did not forward the probe")
        return int(response.read(20))
    finally:
        client.close()


def verify(executable):
    with ExitStack() as stack:
        root = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="cw-gateway-"))).resolve()
        edge = local_replicas.Gateway(root, executable, run.environment())
        ports = []
        for _ in range(2):
            node = stack.enter_context(http.server.ThreadingHTTPServer(("127.0.0.1", 0), Probe))
            threading.Thread(target=node.serve_forever, daemon=True).start()
            stack.callback(node.shutdown)
            ports.append(node.server_port)
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            front = probe.getsockname()[1]

        # Do not bind to the operator's port 58900. Only this isolated copy changes.
        source = (local_replicas.EDGE / "nginx.conf").read_text(encoding="utf-8")
        run.require(source.count("listen 127.0.0.1:58900;") == 1, "Unexpected edge listener")
        (root / "nginx.conf").write_text(source.replace(":58900;", f":{front};"), encoding="utf-8")
        stack.enter_context(patch.object(local_replicas, "EDGE", root))
        edge.configure({"runtime": ports})
        flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
        with subprocess.Popen(edge.command, cwd=root, env=edge.env, creationflags=flags) as proc:
            try:
                for _ in range(60):
                    if proc.poll() is not None or run.reachable(front):
                        break
                    time.sleep(0.05)
                run.require(proc.poll() is None and run.reachable(front), "Temporary gateway startup failed")
                for subset, count in ((ports, 4), (ports[1:], 3), (ports, 4)):
                    edge.configure({"runtime": subset})
                    time.sleep(1.25)
                    answers = [request(front) for _ in range(count)]
                    run.require(set(answers) == set(subset), "Unexpected upstream membership")
                    print("Backend sequence", [ports.index(p) + 1 for p in answers])
            finally:
                try:
                    edge.retire(proc)
                finally:
                    if proc.poll() is None:
                        proc.terminate()
        run.require(not run.reachable(front), "Temporary gateway port is still in use")
        print("PASS both peers, single survivor, restored pair and released port")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--nginx", type=Path, required=True, help="Path to the local Nginx binary")
    verify(ap.parse_args().nginx)
