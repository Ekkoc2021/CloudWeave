"""Instrumented model_fixture for connection comparisons on loopback only.

Use --protocol 1.0 to reproduce the standard fixture's short connections, or
--protocol 1.1 to let the same client reuse them. Payloads and faults are unchanged.
"""
import argparse
from collections import Counter
from http.server import ThreadingHTTPServer
from threading import Lock

from model_fixture import Handler


class MeteredModel(Handler):
    # Bound idle connections in the HTTP/1.1 arm. Both arms share the same timeout.
    timeout = 45
    counters = Counter()
    counter_lock = Lock()

    def do_POST(self):
        with self.counter_lock:
            if not getattr(self, "_has_post", False):
                self._has_post = True
                self.counters["connections"] += 1
            self.counters["requests"] += 1
        super().do_POST()

    def do_GET(self):
        if self.path != "/quality-stats":
            return super().do_GET()
        with self.counter_lock:
            values = dict(self.counters)
        self.reply(dict(protocol=self.protocol_version, **values))


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--protocol", choices=["1.0", "1.1"], required=True)
    MeteredModel.protocol_version = "HTTP/" + cli.parse_args().protocol
    with ThreadingHTTPServer(("127.0.0.1", 18194), MeteredModel) as server:
        server.serve_forever()
