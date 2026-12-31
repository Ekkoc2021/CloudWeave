"""Offline regression tests. Mutations are in memory and never touch checked-in inputs."""

from collections import Counter
from copy import deepcopy
from dataclasses import replace
from html.parser import HTMLParser
import json
import unittest
from unittest.mock import patch

import guard
import inventory


class TableParser(HTMLParser):
    def __init__(self):
        super().__init__()
        self.counts = Counter()
        self.rows = []

    def handle_starttag(self, tag, attrs):
        fields = dict(attrs)
        if tag == "tr" and "data-kind" in fields:
            self.counts[fields["data-kind"]] += 1
            self.rows.append(fields)
        if tag == "script" and "src" in fields:
            raise AssertionError("The migration list must work offline")


class LegacyInventoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.snapshot = inventory.scan()
        cls.ledger = guard.parse_ledger(guard.read(guard.LEDGER))
        cls.pinned = json.loads(guard.read(guard.BASELINE))

    def modified(self, filename, before, after):
        read = inventory.read

        def substitute(path):
            text = read(path)
            if path.name != filename:
                return text
            self.assertIn(before, text)
            return text.replace(before, after, 1)

        with patch.object(inventory, "read", substitute):
            return inventory.scan()

    def test_checked_in_report_and_inventory(self):
        links = guard.check(self.snapshot, self.ledger)
        guard.verify_sources(guard.signature(self.snapshot), self.pinned)
        report = guard.render(self.snapshot, self.ledger, links)
        self.assertEqual(guard.read(guard.REPORT), report)
        parser = TableParser()
        parser.feed(report)
        self.assertEqual(parser.counts, {"API": 218, "PAGE": 1, "TABLE": 82, "JOB": 23})
        self.assertEqual(sum(map(len, links.values())), 16)
        self.assertEqual(links["TABLE cw_invocation"], ["cw_release", "cw_run"])
        self.assertEqual(sum(row["data-risk"] == "待定" for row in parser.rows), 25)

    def test_verb_prefix_scim_and_forward(self):
        owners = self.ledger
        self.assertIn("GET /admin/evaluations/alerts/{id}", owners)
        self.assertIn("POST /admin/evaluations/probes", owners)
        self.assertIn("GET /admin/evaluations/jobs", owners)
        self.assertIn("GET /v1/workflow-runs/{id}", owners)
        self.assertIn("DELETE /v1/workflow-runs/{id}", owners)
        self.assertIn("PATCH /identity/scim/v2/Users/{id}", owners)
        self.assertIn("POST /v1/console/logout", owners)
        self.assertIn("PAGE GET /apps/{key}", owners)
        self.assertEqual(owners["PUT /admin/agents/{agentKey}/configured-draft"].risk, "待定")
        self.assertEqual(owners["POST /v1/agents/{agentKey}/tool-approvals"].owners, ("tool",))
        self.assertEqual(owners["GET /v1/runs/{runId}/events"].owners, ("runtime",))

    def test_path_shape_preserves_external_parameter_names(self):
        origin = self.snapshot.items["GET /v1/runs/{runId}/events"].origin
        self.assertIn("GET /v1/runs/{id}/events", origin)

    def test_removed_mapping_and_verb_change_are_rejected(self):
        for after in ("", '@PostMapping("/v1/runs/{id}")'):
            with self.subTest(after=after), self.assertRaisesRegex(ValueError, "OpenAPI only"):
                self.modified("RunApi.java", '@GetMapping("/v1/runs/{id}")', after)

    def test_fully_qualified_job_cannot_disappear_from_scan(self):
        with self.assertRaisesRegex(ValueError, "fully qualified"):
            self.modified("Worker.java", "@Scheduled", "@org.springframework.scheduling.annotation.Scheduled")

    def test_changed_scheduling_config_is_rejected(self):
        changed = self.modified("Worker.java", "cw.queue-poll-ms:200", "cw.queue-poll-ms:240")
        with self.assertRaisesRegex(ValueError, "scheduled"):
            guard.verify_sources(guard.signature(changed), self.pinned)

    def test_sql_change_with_identical_tables_is_rejected(self):
        changed = self.modified("V3__knowledge.sql", "vector(1024)", "vector(768)")
        with self.assertRaisesRegex(ValueError, "V3__knowledge"):
            guard.verify_sources(guard.signature(changed), self.pinned)

    def test_contract_change_with_identical_paths_is_rejected(self):
        changed = self.modified("agent-runtime.openapi.json", "发起一轮对话或任务", "兼容性测试")
        with self.assertRaisesRegex(ValueError, "agent-runtime.openapi"):
            guard.verify_sources(guard.signature(changed), self.pinned)

    def test_removing_either_side_cannot_erase_an_item(self):
        for key in ["JOB runtime.Worker#poll", "GET /v1/agents", "TABLE cw_chunk"]:
            with self.subTest(key=key):
                changed = deepcopy(self.snapshot)
                del changed.items[key]
                with self.assertRaisesRegex(ValueError, "Removed"):
                    guard.check(changed, self.ledger)
                without_assignment = self.ledger.copy()
                del without_assignment[key]
                with self.assertRaisesRegex(ValueError, "Unassigned"):
                    guard.check(self.snapshot, without_assignment)

    def test_duplicate_path_with_new_parameter_name_is_rejected(self):
        seen = {}
        inventory.put_route(seen, "POST /v1/{key}", "original")
        with self.assertRaisesRegex(ValueError, "Duplicate route"):
            inventory.put_route(seen, "POST /v1/{name}", "duplicate")
        with self.assertRaisesRegex(ValueError, "Duplicate JSON"):
            json.loads('{"get": {}, "get": {}}', object_pairs_hook=inventory.unique_pairs)

    def test_unknown_duplicated_and_multi_owner_routes_are_rejected(self):
        header = "resource\towner\treview\tcheck\n"
        row = "GET /v1/agents\tstudio\t跨域\tverify\n"
        for text in (row + row, row.replace("studio", "typo"), row.replace("studio", "studio+runtime")):
            with self.subTest(text=text), self.assertRaises(ValueError):
                guard.parse_ledger(header + text)

    def test_cross_domain_fk_requires_explicit_review(self):
        key = "TABLE cw_usage"
        decisions = self.ledger.copy()
        decisions[key] = replace(decisions[key], risk="单域")
        with self.assertRaisesRegex(ValueError, "Unmarked cross-service FK"):
            guard.check(self.snapshot, decisions)

    def test_report_escapes_summary_markup(self):
        changed = deepcopy(self.snapshot)
        changed.items["GET /v1/me"].title = "<script>alert(1)</script>"
        report = guard.render(changed, self.ledger, guard.check(changed, self.ledger))
        self.assertNotIn("<script>alert(1)</script>", report)
        self.assertIn("&lt;script&gt;alert(1)&lt;/script&gt;", report)


if __name__ == "__main__":
    unittest.main()
