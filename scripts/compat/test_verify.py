"""Negative checks for the acceptance runner. No middleware is required."""
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch

import verify


class AcceptanceGateTest(TestCase):
    def test_preflight_refuses_missing_fixtures(self):
        with self.assertRaisesRegex(ValueError, "CW_COMPAT_VECTOR"):
            verify.validate({})

    def test_rejects_shared_or_remote_database(self):
        env = dict.fromkeys(verify.REQUIRED, "test")
        env["CW_COMPAT_VECTOR"] = "true"
        env["CW_COMPAT_DB_URL"] = env["CW_AUDIT_TC_URL"] = "jdbc:postgresql://127.0.0.1:5432/test"
        with self.assertRaisesRegex(ValueError, "distinct"):
            verify.validate(env)
        env["CW_COMPAT_DB_URL"] = "jdbc:postgresql://db.example.invalid:5432/db"
        with self.assertRaisesRegex(ValueError, "disposable local"):
            verify.validate(env)

    @patch.object(verify, "TESTS", {"app": {"ExampleTest": 1}})
    def test_missing_skipped_failed_or_empty_suite_cannot_pass(self):
        with TemporaryDirectory() as temp:
            root = Path(temp)
            reports = root / "services/app/target/surefire-reports"
            reports.mkdir(parents=True)
            with self.assertRaisesRegex(ValueError, "Missing"):
                verify.collect(root)
            xml = reports / "TEST-ExampleTest.xml"
            for attr in ("skipped", "failures", "errors", "empty", "success"):
                xml.write_text(
                    f'<testsuite name="ExampleTest" errors="{int(attr == "errors")}" '
                    f'failures="{int(attr == "failures")}" skipped="{int(attr == "skipped")}" '
                    f'tests="{int(attr != "empty")}">'
                    + ("" if attr == "empty" else '<testcase name="case"/>') + '</testsuite>',
                    encoding="utf-8",
                )
                if attr == "success":
                    self.assertEqual(verify.collect(root)["app"]["ExampleTest"], ["case"])
                else:
                    with self.assertRaises(ValueError):
                        verify.collect(root)
