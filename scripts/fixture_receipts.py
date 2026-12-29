"""Injected only into the stage 54 private lab. No request bodies or business IDs are retained."""
from collections import Counter
from threading import Lock
from uuid import UUID
import json
import re
import socket
import time


def handlers(tool, arm, hold_ms):
    receipts = Counter()
    unseen = 0
    overlap = set()
    lock = Lock()

    class Lookup(tool.Fixture):
        protocol_version = "HTTP/1.1" if arm in ("keep", "reuse") else "HTTP/1.0"
        disable_nagle_algorithm = arm == "reuse"

        def end_headers(self):
            if arm == "close":
                self.send_header("Connection", "close")
            super().end_headers()

        def do_POST(self):
            nonlocal unseen
            with lock:
                value = self.headers.get("X-CloudWeave-Call", "")
                if len(receipts) >= 200000 or not re.fullmatch(r"[0-9a-f-]{36}", value):
                    unseen += 1
                else:
                    receipts[UUID(value).int] += 1
            super().do_POST()
            if not hold_ms:
                return
            # Diagnostic arm only. Peek, never consume or evaluate a second request.
            time.sleep(hold_ms/1000)
            try:
                data = self.connection.recv(4096, socket.MSG_PEEK | socket.MSG_DONTWAIT)
            except OSError:
                return
            hit = re.search(rb"(?im)^X-CloudWeave-Call: ([a-f0-9-]{36})\r", data)
            if hit:
                with lock:
                    overlap.add(UUID(hit[1].decode()).int)

    class Audit(tool.Fixture):
        def do_GET(self):
            if self.path == "/count":
                return self.reply(tool.count)
            if self.path != "/receipts":
                return self.send_error(404)
            with lock:
                totals = dict(arm=arm, holdMs=hold_ms, handled=tool.count, unique=len(receipts),
                              duplicate=sum(receipts.values())-len(receipts), untracked=unseen,
                              previousSocket=len(overlap), overlapMissing=len(overlap-receipts.keys()))
            self.reply(totals)

        def do_POST(self):
            # Used only for failed outbound IDs, through the private lab bridge.
            if self.path != "/receipts" or not 1 <= int(self.headers.get("Content-Length", 0)) <= 16384:
                return self.send_error(400)
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            if not isinstance(body, list) or len(body)>256 or not all(
                    isinstance(i,str) and re.fullmatch(r"[a-f0-9-]{36}",i) for i in body):
                return self.send_error(400)
            ids = [UUID(item).int for item in body]
            with lock:
                results = [[receipts.get(key, 0), key in overlap] for key in ids]
            self.reply(results)

    return Lookup, Audit
