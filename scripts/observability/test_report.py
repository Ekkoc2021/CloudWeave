"""Synthetic fixtures exercise the offline viewer, linkage and exporter without running services."""
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import report


class ReportTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.source = self.folder / "local.jsonl"
        self.run_id = "db873ee7-48b8-48a4-bd8e-fe41d503235f"
        admission = dict(domain="runtime", kind="http", operation="POST /v1/agents/{agentKey}/runs",
                         peer="edge", traceId="a" * 32, spanId="1" * 16, parent="", runId=self.run_id,
                         startMs=1234, durationUs=500, status=202)
        worker = dict(admission, kind="worker", operation="run.execute", peer="queue",
                      traceId="b" * 32, spanId="2" * 16, startMs=1235, durationUs=5000, status=200)
        model = dict(worker, domain="model", kind="rpc", operation="model.generate", peer="runtime",
                     runId="", spanId="3" * 16, parent=worker["spanId"], startMs=1236, durationUs=2000)
        other = dict(admission, traceId="c" * 32, runId="", status=500)
        self.events = [admission, worker, model, other]
        self.rules = json.loads((report.ROOT / "deploy/observability/alerts.json").read_text())
        self.write(self.events)

    def write(self, records):
        self.source.write_text("".join(json.dumps(item) + "\n" for item in records), encoding="utf-8")

    def test_only_observed_successful_chains_can_pass(self):
        admission, worker, model, _ = self.events
        selected = report.select(report.read(self.source), run=self.run_id)
        self.assertEqual(selected, [admission, worker, model])
        self.assertEqual(report.correlated(selected), {self.run_id})
        self.assertFalse(report.correlated(report.select(self.events, trace=admission["traceId"])))
        for invalid in [{"status": 502}, {"parent": ""}, {"traceId": "c"*32}, {"peer": "studio"}]:
            self.assertFalse(report.correlated([admission, worker, dict(model, **invalid)]))

    def test_otlp_duration_in_nanoseconds_and_asynchronous_root(self):
        groups = report.otlp(self.events)["resourceSpans"]
        model = groups[0]["scopeSpans"][0]["spans"][0]
        workers = groups[1]["scopeSpans"][0]["spans"]
        self.assertEqual(model["startTimeUnixNano"], "1236000000")
        self.assertEqual(model["endTimeUnixNano"], "1238000000")
        self.assertEqual(model["parentSpanId"], workers[1]["spanId"])
        self.assertNotIn("parentSpanId", workers[1])
        self.assertEqual(workers[2]["status"], {"code": 2})

    def test_duplicate_and_untrusted_records_are_rejected(self):
        good = self.events[0]
        for events in ([], [good, good], [dict(good, parent=good["spanId"])],
                       [dict(good, body="private")], [dict(good, operation="/private")]):
            self.write(events)
            with self.assertRaises(ValueError):
                report.read(self.source)

    def test_warning_thresholds_and_minimum_volume(self):
        sample = self.events[2]
        self.assertEqual(report.alerts(self.events, self.rules)["groupsChecked"], 0)
        batch = [sample] * 18 + [dict(sample, status=500), dict(sample, durationUs=25_000_000)]
        result = report.alerts(batch, self.rules)
        self.assertEqual([a["metric"] for a in result["alerts"]], ["errorPercent"])
        batch[0] = dict(sample, durationUs=20_000_000)
        self.assertEqual(report.alerts(batch, self.rules)["alerts"][-1]["value"], 20_000)
        self.assertEqual(report.alerts([dict(sample, status=429)] * 20, self.rules)
                         ["alerts"][0]["metric"], "rejectedPercent")
        with self.assertRaises(ValueError):
            report.alerts(batch, dict(self.rules, minimumSpans=True))

    def test_cli_self_contained_outputs_and_alert_exit_code(self):
        page = self.folder / "out.html"
        output = self.folder / "out.json"
        rules = self.folder / "thresholds.json"
        rules.write_text(json.dumps(dict(self.rules, minimumSpans=1)))
        args = ["report.py", str(self.source), "--html", str(page), "--otlp", str(output),
                "--require-run", "--alerts", str(rules)]
        with patch.object(sys, "argv", args), contextlib.redirect_stdout(io.StringIO()), self.assertRaises(
                SystemExit) as exit_status:
            report.main()
        self.assertEqual(exit_status.exception.code, 3)
        view = page.read_text(encoding="utf-8")
        self.assertIn(self.run_id, view)
        self.assertNotIn("/*SPANS*/", view)
        self.assertNotIn("<script src", view)
        self.assertEqual(len(json.loads(output.read_text())["resourceSpans"]), 2)


if __name__ == "__main__":
    unittest.main()
