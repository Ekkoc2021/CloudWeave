"""Unit checks for redaction and 1-based slices. The full Nginx exercise lives in verify.py."""
import json
import re
import tempfile
import unittest
from pathlib import Path

from audit import DOMAINS, inventory, summarize


def row(method, uri, status, upstream):
    return f"{'a' * 32} {method} {uri} {status} upstream={upstream} time=0.002 upstream_time=0.001\n"


class AuditTest(unittest.TestCase):
    def audit(self, lines, start=1, end=None):
        with tempfile.TemporaryDirectory(prefix="cw-audit-") as tmp:
            path = Path(tmp) / "results.log"
            path.write_bytes("".join(lines).encode())
            data = summarize(path, start, end)
        self.assertNotIn("synthetic-secret", json.dumps(data))
        return data

    def test_complete_slice_and_redaction(self):
        lines = ["synthetic-secret\n"]
        for resource, owner in inventory():
            method, template = resource.split(" ", 1)
            path = re.sub(r"\{[^}]+}", "synthetic-secret", template)
            lines.append(row(method, path + "?k=synthetic-secret", 200, f"127.0.0.1:{58901 + DOMAINS.index(owner)}"))
        lines.append("synthetic-secret\n")
        result = self.audit(lines, 2, len(lines) - 1)
        self.assertEqual(len(lines) - 2, result["total"])
        self.assertEqual(result["total"], result["observed"])
        self.assertEqual(result["total"], result["success"])
        self.assertEqual([], result["routingErrors"])
        self.assertEqual([], result["serverErrors"])

    def test_wrong_port_replay_errors_page_and_head(self):
        result = self.audit([
            row("GET", "/identity/status", 200, "127.0.0.1:58902"),
            row("GET", "/identity/status", 503, "127.0.0.1:58901"),
            row("GET", "/identity/status", 200, "127.0.0.1:58901, 127.0.0.1:58901"),
            row("HEAD", "/identity/status", 200, "127.0.0.1:58901"),
            row("GET", "/", 200, "127.0.0.1:58902"),
            row("GET", "/learn", 302, "-"),
            row("POST", "/v1/agents/synthetic-secret/runs", 404, "-"),
            row("GET", "/actuator/health", 404, "-"),
            row("GET", "/apps/synthetic-secret", 502, "127.0.0.1:58902"),
            "synthetic-secret\n"
        ])
        self.assertEqual(1, result["observed"])
        self.assertEqual(0, result["success"])
        self.assertEqual([1, 3, 7, 10], [item["line"] for item in result["routingErrors"]])
        self.assertEqual([2, 9], [item["line"] for item in result["serverErrors"]])


if __name__ == "__main__":
    unittest.main()
