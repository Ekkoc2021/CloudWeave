"""Tests for the privacy boundary and matching order of the acceptance report."""
import json
from pathlib import Path
import tempfile
import unittest

import route_coverage as coverage


class CoverageTests(unittest.TestCase):
    def test_literal_routes_win_and_only_templates_survive(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "gateway.log"
            path.write_text(
                "rid GET /learn/status 200 upstream=local\n"
                "rid GET /learn/lesson.html?credential=private 200 upstream=local\n"
                "rid GET /admin/dispatches/page 403 upstream=local\n"
                "rid POST /v1/agents/synthetic-key/invoke 503 upstream=local\n"
                "rid GET /apps/synthetic-key 200 upstream=local\n"
                "rid GET /not-in-inventory 200 upstream=local\n", encoding="utf8")
            result = coverage.report(coverage.summarize([path]))
            by_name = {row["route"]: row["responses"] for row in result["routes"]}
            self.assertEqual(4, result["observed"])
            self.assertEqual(2, result["success"])
            self.assertEqual({"2xx": 1}, by_name["GET /learn/{file}"])
            self.assertEqual({"2xx": 1}, by_name["GET /learn/status"])
            self.assertEqual({"4xx": 1}, by_name["GET /admin/dispatches/page"])
            for private in ("synthetic-key", "credential=private", "lesson.html"):
                self.assertNotIn(private, json.dumps(result))


if __name__ == "__main__":
    unittest.main()
