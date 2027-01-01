"""Offline admission checks. No processes, credentials, sockets or database connections."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, call, patch

import paired_observer as observer


class ObserverTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.roles = {d: str(i) * 32 for i, d in enumerate(sorted(observer.DOMAINS))}
        self.online = {"model": "m"*36, "knowledge": "k"*36, "runtime": self.roles["runtime"]}
        self.write("roles.json", self.roles)
        self.write("online.json", self.online)
        for suffix, digit in (("_m", "a"), ("_r", "b")):
            (self.home / (observer.ISOLATED + suffix + ".pw")).write_text(digit*64, encoding="ascii")
        scope = patch.dict(os.environ, {
            "CW_SOAK": "isolated", "CW_REHEARSAL_DB": observer.ISOLATED,
            "CW_TEST_URL": "http://127.0.0.1:58900", "CW_DB_PORT": "58487",
            "CW_ROLE_HOME": str(self.home), "CW_LEDGER_HOME": str(self.home),
            "CW_ADMIN_TOKEN": "synthetic-admin", "CW_SECOND_TOKEN": "synthetic-other",
            "CW_DB_PASSWORD": "old", "CW_ONLINE_PASSWORD": "old", "JAVA_TOOL_OPTIONS": "old"
        }, clear=True)
        scope.start()
        self.addCleanup(scope.stop)

    def write(self, name, value):
        (self.home / name).write_text(json.dumps(value), encoding="utf-8")

    def test_privileges_are_specific_to_each_observer(self):
        archive = observer.observer_env(ledger=False)
        self.assertEqual(archive["CW_DB_PASSWORD"], self.roles["studio"])
        self.assertEqual(archive["CW_ONLINE_PASSWORD"], self.online["runtime"])
        ledger = observer.observer_env(ledger=True)
        self.assertEqual(ledger["CW_DB_USER"], "cw_schema_118a_online_runtime")
        self.assertEqual(ledger["CW_DB_PASSWORD"], self.online["runtime"])
        self.assertNotIn("CW_ONLINE_PASSWORD", ledger)
        for values in (archive, ledger):
            self.assertNotIn("CW_ADMIN_TOKEN", values)
            self.assertNotIn("CW_SECOND_TOKEN", values)
            self.assertNotIn("JAVA_TOOL_OPTIONS", values)
            self.assertNotIn(self.online["model"], values.values())
        self.assertEqual(os.environ["CW_DB_PASSWORD"], "old")

    def test_wrong_mode_and_non_loopback_fail_closed(self):
        for name, value in (("CW_SOAK", "prod"), ("CW_DB_PORT", "5432"),
                            ("CW_REHEARSAL_DB", "cw_schema_unknown"),
                            ("CW_TEST_URL", "http://other-host:58900")):
            with patch.dict(os.environ, {name: value}), self.assertRaises(ValueError):
                observer.observer_env(ledger=True)

    def test_role_pair_must_match_the_new_layout(self):
        for bad in ({**self.online, "runtime": "x"*32}, {**self.online, "tool": "x"*32},
                    {**self.online, "model": self.roles["studio"]}):
            self.write("online.json", bad)
            with self.assertRaises(ValueError):
                observer.observer_env(ledger=False)
        (self.home / "online.json").write_text('{"runtime":"a","runtime":"b"}', encoding="utf-8")
        with self.assertRaises(ValueError):
            observer.observer_env(ledger=False)

    def test_reused_ledger_password_blocked_before_freezing(self):
        (self.home / (observer.ISOLATED + "_m.pw")).write_text("b"*64, encoding="ascii")
        with self.assertRaises(ValueError):
            observer.observer_env(ledger=True)

    def test_denied_run_failure_always_restores_the_owned_change(self):
        import reservation
        checks = Mock()
        checks.request.side_effect = [{"project": "line-a"}, {"runId": "denied"}, [], {"status": "completed"}]
        checks.publish.return_value = "line"
        checks.chat.return_value = ("normal", 2)
        marker = "cd87cc39-6698-4572-b756-befcaa104a02"
        with patch.object(reservation, "Checks", return_value=checks), \
                patch.object(reservation, "audit", return_value="change_id=" + marker) as audit, \
                patch("builtins.print"), self.assertRaises(AssertionError):
            reservation.main()
        self.assertEqual(audit.call_args_list, [
            call("check", "line-a"), call("freeze", "line-a"), call("restore", "line-a", marker)])

    def test_observer_failure_precedes_application_writes(self):
        import online
        with patch.dict(os.environ, {"CW_PG_DRIVER": "stub"}), \
                patch.object(online.subprocess, "run", side_effect=RuntimeError("wrong pair")), \
                patch.object(online.api, "call") as call_api, self.assertRaises(RuntimeError):
            online.main()
        call_api.assert_not_called()

    def test_previous_supported_layout_keeps_its_environment(self):
        with patch.dict(os.environ, {"CW_REHEARSAL_DB": "cw_schema_105final"}):
            self.assertIsNone(observer.observer_env(ledger=True))
            self.assertIsNone(observer.observer_env(ledger=False))


if __name__ == "__main__":
    unittest.main()
