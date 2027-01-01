"""Verify that local telemetry never forwards arbitrary application text."""
import io
import json
import re
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import run
from trace_sink import ACTIONS, DOMAINS, TraceWriter, safe, templates


class TraceTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.dest = self.folder / "local.jsonl"
        self.event = dict(domain="runtime", kind="rpc", operation="runtime.evaluate", peer="evaluation",
                          traceId="a" * 32, spanId="b" * 16, parent="", runId="", startMs=1,
                          durationUs=240, status=200)

    def test_only_approved_fields_templates_and_identifiers_are_accepted(self):
        allowed = templates(run.ROOT)
        self.assertTrue(safe(self.event, allowed))
        self.assertTrue(safe(dict(self.event, operation="runtime.previewText", peer="studio"), allowed))
        self.assertTrue(safe(dict(self.event, kind="http", operation="GET /v1/agents", peer="edge"), allowed))
        self.assertTrue(safe(dict(self.event, kind="worker", operation="run.execute", peer="queue"), allowed))
        for changes in [{"operation": "secret"}, {"durationUs": True}, {"status": 777},
                        {"domain": "private"}, {"traceId": "0" * 32}, {"parent": "untrusted"},
                        {"kind": "http", "operation": "GET /v1/agents/customer", "peer": "edge"},
                        {"response": "confidential"}, {"peer": ["iam"]}, {"runId": "user-1"}]:
            self.assertFalse(safe(dict(self.event, **changes), allowed), changes)

    def test_every_named_provider_action_has_an_explicit_trace_policy(self):
        # Do not derive the production allowlist at runtime. Review both missing
        # and stale names when a Dubbo provider changes its signed action.
        literal = re.compile(r'(?:\bchannel\.serve\(\s*\w+,|\bString\s+ACTION\s*=)\s*"([a-z]+\.\w+)"')
        actions = set()
        for domain in DOMAINS | {"domain-boot"}:
            source = run.ROOT / "services" / domain / "src/main/java"
            for file in source.rglob("*.java"):
                actions.update(literal.findall(file.read_text(encoding="utf-8")))
        self.assertSetEqual(actions, set(ACTIONS))

    def test_log_projection_is_size_bounded_and_exclusive(self):
        sink = TraceWriter(self.dest, run.ROOT, maximum=1)
        good = b"unused-context cw_span " + json.dumps(self.event).encode() + b"\n"
        fake = b"cw_span " + json.dumps(dict(self.event, data="private")).encode() + b"\n"
        run.diagnostics("runtime", io.BytesIO(b"secret\ncw_span {bad json\n" + fake + good + good), sink)
        run.diagnostics("iam", io.BytesIO(good), sink)
        sink.close()
        self.assertEqual((sink.written, sink.dropped), (1, 4))
        self.assertEqual(json.loads(self.dest.read_text()), self.event)
        with self.assertRaises(FileExistsError):
            TraceWriter(self.dest, run.ROOT)

    def test_same_stop_marker_and_trace_target_are_rejected_before_preflight(self):
        args = SimpleNamespace(config=self.folder/"local.json", stop_file=self.dest, trace_report=self.dest)
        with patch.object(run, "settings", return_value=None), self.assertRaises(run.Refused):
            run.run(args)


if __name__ == "__main__":
    unittest.main()
