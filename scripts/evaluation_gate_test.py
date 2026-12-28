"""Offline regressions for the CI decision. No credentials, network or database."""
import os
import unittest
from unittest.mock import patch

from evaluation_gate import check, reader


class ReleaseCheck(unittest.TestCase):
    def setUp(self):
        self.job = dict(id="new", suiteId="suite", releaseId="release", mode="LIVE",
                        status="COMPLETED", total=1, done=1)
        self.detail = dict(job=self.job, samples=[{}], report={"passed": True},
                           reviews=[dict(baseline="old", decision="ACCEPT")])
        self.pair = dict(passed=True, alerts=[])

    def evaluate(self, baseline="old"):
        routes = {"/jobs/new": self.detail, "/jobs/new/compare?baseline=old": self.pair}
        return check(routes.__getitem__, "new", baseline, "suite", "release")

    def test_bound_to_exact_candidate(self):
        self.assertTrue(self.evaluate())
        self.assertFalse(self.evaluate("new"))
        for field, value in dict(id="other", mode="REPLAY", suiteId="old-suite", releaseId="old",
                                 status="RUNNING", done=0, total=2).items():
            with self.subTest(field=field), patch.dict(self.job, {field: value}):
                self.assertFalse(self.evaluate())

    def test_one_explicit_decision_for_this_baseline(self):
        accept = self.detail["reviews"][0]
        for reviews in [[], [accept, accept], [dict(accept, baseline="other")],
                        [dict(accept, decision="REWORK")]]:
            with self.subTest(reviews=reviews), patch.dict(self.detail, reviews=reviews):
                self.assertFalse(self.evaluate())

    def test_single_run_and_pair_must_both_pass(self):
        for value in (False, 1, "true", None):
            with self.subTest(value=value), patch.dict(self.detail["report"], passed=value):
                self.assertFalse(self.evaluate())
            with self.subTest(value=value), patch.dict(self.pair, passed=value):
                self.assertFalse(self.evaluate())
        self.pair["alerts"] = ["regression"]
        self.assertFalse(self.evaluate())

    def test_trusted_origin_required(self):
        with patch.dict(os.environ, CW_SOAK=""):
            for origin in ("http://127.0.0.1:8080", "https://user@example.org", "https://example.org/p",
                           "https://example.org?q=1", "https://example.org#x", "http://example.org"):
                with self.subTest(origin=origin), self.assertRaises(ValueError):
                    reader(origin, "example")
        with patch.dict(os.environ, CW_SOAK="isolated"):
            self.assertTrue(callable(reader("http://127.0.0.1:8080", "example")))
            with self.assertRaises(ValueError):
                reader("http://example.org", "example")

    @patch("http.client.HTTPSConnection")
    def test_only_reads_no_redirects_or_truncated_evidence(self, https):
        conn = https.return_value
        response = conn.getresponse.return_value
        read = reader("https://eval.example.org", "example")
        response.status = 302
        with self.assertRaises(ValueError):
            read("/jobs/new")
        conn.request.assert_called_once_with("GET", "/admin/evaluations/jobs/new",
                                             headers={"Authorization": "Bearer example"})
        conn.close.assert_called_once()
        response.status = 200
        response.read.return_value = b"{}" + b" " * (8 * 1024 * 1024)
        with self.assertRaises(ValueError):
            read("/jobs/new")
        response.read.return_value = b"{}"
        self.assertEqual(read("/jobs/new"), {})


if __name__ == "__main__":
    unittest.main()
