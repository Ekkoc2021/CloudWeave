"""Offline unit tests. All dependencies that perform HTTP are replaced with local fakes."""
import os
import sys
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, call, patch

import evaluation_memory_lifecycle as lab


class DriverTest(unittest.TestCase):
    def test_isolation_guard_rejects_non_loopback_before_client_construction(self):
        fake_tokens = dict(CW_ADMIN_TOKEN="a"*40, CW_USER_TOKEN="b"*40, CW_SECOND_TOKEN="c"*40)
        for origin, flag in [("https://invalid.example", "isolated"),
                             ("http://127.0.0.1:80/path", "isolated"),
                             ("http://127.0.0.1:80", "production")]:
            env = dict(fake_tokens, CW_TEST_URL=origin, CW_SOAK=flag)
            with patch.dict(os.environ, env, clear=True), self.assertRaises(SystemExit):
                lab.local_environment()

    def test_labels_never_export_answer_text(self):
        self.assertEqual(lab.classify(lab.OLD.lower()), "OLD")
        self.assertEqual(lab.classify(lab.NEW), "NEW")
        self.assertEqual(lab.classify(" NONE "), "NONE")
        self.assertEqual(lab.classify(lab.OLD + " and " + lab.NEW), "BOTH")
        for text in ("", lab.NEW + "0", "explanation " + lab.NEW):
            self.assertEqual(lab.classify(text), "OTHER")
        data = dict(proof=dict.fromkeys(lab.RULES, True), probes=[
            dict(stage="UPDATED", revision=2, personalCount=1, session=4, reply="BOTH")])
        self.assertEqual(lab.labels(data), dict(read4="UPDATED V2 C1 BOTH",
            controls="stale=true previous=true deleted=true cleaned=true"))

    def test_exact_conflict_and_three_descendant_checks(self):
        self.assertFalse(lab.conflict(Mock(), "/path", {}))
        self.assertTrue(lab.conflict(Mock(side_effect=AssertionError(("path", 409))), "/path", {}))
        with self.assertRaises(AssertionError):
            lab.conflict(Mock(side_effect=AssertionError(("path", 404))), "/path", {})
        request = Mock()
        self.assertTrue(lab.hidden(request, dict(runId="one")))
        self.assertEqual(request.call_args_list, [
            call("/v1/runs/one" + s, status=404) for s in ("", "/events", "/context")])

    def test_untracked_source_is_never_removed(self):
        request = Mock()
        lab_run = lab.Experiment("simulated", "agent", request)
        with self.assertRaises(AssertionError):
            lab_run.delete(dict(sourceRun="other", id="id", slot="format", revision=1))
        request.assert_not_called()

    def test_cleanup_retries_only_own_inflight_run_and_continues_after_failure(self):
        request = Mock(return_value={"entries": []})
        lab_run = lab.Experiment("simulated", "agent", request)
        lab_run.runs = [dict(runId=n) for n in ("a", "b", "c")]
        ok = dict(erased=1, pendingCleanup=0)
        forget = Mock(side_effect=[AssertionError(("erase", 409)), ok, TimeoutError(), ok])
        with patch.dict(sys.modules, {"memory_check": SimpleNamespace(forget=forget)}):
            with self.assertRaisesRegex(RuntimeError, "session2"):
                lab_run.cleanup()
        self.assertEqual(forget.call_count, 4)
        self.assertIn(call("/v1/runs/a/cancel", {}, token="simulated"), request.call_args_list)
        self.assertIn(call("/v1/runs/c", status=404, token="simulated"), request.call_args_list)

    def test_confirm_disable_even_if_rotation_reply_is_lost(self):
        request = Mock(side_effect=[AssertionError(("revoke", 409)), dict(profile=dict(enabled=False))])
        lab.revoke(request, "/synthetic", [])
        self.assertEqual(request.call_args_list,
                         [call("/synthetic/revoke", dict(expectedVersion=n)) for n in (1, 2)])

    def test_cleanup_error_does_not_skip_key_revocation_or_template_disable(self):
        events = []
        def request(path, **kwargs):
            if path == "/v1/me":
                return dict(role="OWNER") if not kwargs else dict(channel="KEY", role="VIEWER", delegable=False)
            self.assertEqual(path, "/v1/access")
            return ["agent"]
        def template(*args, **kwargs):
            events.append("enable" if kwargs.get("enabled", True) else "disable")
        def cleanup():
            events.append("cleanup")
            raise TimeoutError()
        resources = {
            "access_check": SimpleNamespace(MEMBERS="member", profile=lambda rights: rights,
                                             rotate=Mock(return_value="simulated"), save=Mock(), scope=lambda x: x),
            "memory_check": SimpleNamespace(settings=Mock(), template=template),
            "resilience_check": SimpleNamespace(app=Mock(return_value="agent"), model=Mock()),
            "smoke": SimpleNamespace(request=request, TAG="unit"),
        }
        with patch.dict(sys.modules, resources), patch.object(lab.Experiment, "execute", return_value={}), \
                patch.object(lab.Experiment, "cleanup", side_effect=cleanup), \
                patch.object(lab, "revoke", side_effect=lambda *args: events.append("revoke")):
            with self.assertRaises(TimeoutError):
                lab.collect(False)
        self.assertEqual(events, ["enable", "cleanup", "revoke", "disable"])


if __name__ == "__main__":
    unittest.main()
