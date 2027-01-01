"""Offline checks for optional loopback Runtime and Model replicas and gateway membership."""
import contextlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.parse import parse_qs

import local_replicas as replicas
import run


class ReplicaTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.marker = self.root / "turn.stop"
        self.ports = replicas.ports(run.PORTS, ("runtime", "model"))
        self.children = {name: Mock() for name in self.ports}
        for child in self.children.values():
            child.poll.return_value = None

    def test_optional_instances_have_distinct_fixed_ports(self):
        self.assertEqual(replicas.ports(run.PORTS, ()), run.PORTS)
        self.assertEqual(len({p for pair in self.ports.values() for p in pair}), 18)
        self.assertEqual(self.ports["runtime-2"], (58923, 58933))
        self.assertEqual(self.ports["model-2"], (58924, 58934))
        for bad in (["model", "model"], ["unknown"], ["../runtime"]):
            with self.assertRaises(ValueError):
                replicas.ports(run.PORTS, bad)

    def test_extra_listener_conflict_aborts_before_start(self):
        with patch.object(run.socket, "socket") as factory, patch.object(run, "reachable") as probe:
            bind = factory.return_value.__enter__.return_value.bind
            bind.side_effect = [None] * 17 + [OSError()]
            with self.assertRaisesRegex(run.Refused, "model-2 port 58934"):
                run.preflight({}, None, self.ports)
            probe.assert_not_called()

    def test_same_identity_and_ledger_separate_folder_and_ports(self):
        settings = run.Settings({"cw": {}}, "cw_split87",
                                {"model": "stub", "cw_msm": "ledger"},
                                {"username": "u", "password": "p"}, False,
                                run.LEDGERS, {"PostgreSQL": 1234, "Nacos": 1235, "Seata TC": 1236})
        rpc = run.keys()["model"]
        first = run.configure("model", self.root / "model", rpc, settings)
        second = run.configure("model", self.root / "model-2", rpc, settings, self.ports["model-2"])
        self.assertEqual(first["cw"]["rpc"], second["cw"]["rpc"])
        self.assertEqual(first["cw"]["reservation"], second["cw"]["reservation"])
        self.assertEqual(first["spring"], second["spring"])
        self.assertEqual(second["server"]["port"], 58924)
        self.assertEqual(second["dubbo"]["protocol"]["port"], 58934)
        self.assertNotEqual(first["dubbo"]["registry"]["file"], second["dubbo"]["registry"]["file"])

    def test_registration_must_include_both_healthy_ports_on_loopback(self):
        def instance(port):
            return {"ip": "127.0.0.1", "healthy": True, "enabled": True, "port": port}
        config = {"username": "user", "password": "fake"}
        both = {"model": (58914, 58934)}
        second = instance(58934)
        for row, expected in ((second, True), ({**second, "ip": "localhost."}, True),
                              ({**second, "healthy": False}, False), ({**second, "enabled": False}, False),
                              ({**second, "ip": "198.51.100.1"}, False), (instance(58914), False)):
            with patch.object(replicas, "_json",
                              side_effect=[{"accessToken": "stub"}, {"data": [instance(58914), row]}]) as api:
                self.assertEqual(replicas.discovered(config, 18848, both), expected)
                request = api.call_args_list[1]
                self.assertEqual(request.kwargs["token"], "stub")
                self.assertNotIn("stub", request.args[1])
                self.assertEqual(parse_qs(request.args[1].split("?")[1])["serviceName"],
                                 ["providers:io.cloudweave.domain.v1.Models::"])
        with patch.object(replicas, "_json", side_effect=[
                {"accessToken": "stub"}, {"data": [instance(58914), second, instance(58954)]}]):
            self.assertFalse(replicas.discovered(config, 18848, both))
        for error in (OSError(), ValueError(), KeyError()):
            with patch.object(replicas, "_json", side_effect=error):
                self.assertFalse(replicas.discovered(config, 18848, both))

    def test_gateway_waits_for_nacos_before_accepting_traffic(self):
        gateway = Mock()
        with patch.object(run, "ready", return_value=True):
            with self.assertRaisesRegex(run.Refused, "Nacos provider registrations"):
                run.supervise(self.children, 0, gateway, self.marker, self.ports, lambda: False)
        gateway.assert_not_called()

    def supervise(self, capture, ready=lambda name: True):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), patch.object(run, "ready", side_effect=ready), \
                patch.object(run.STOP, "wait", side_effect=[False] * 12 + [True]):
            run.supervise(self.children, 5, capture, self.marker, self.ports, lambda: True)
        return output.getvalue()

    def test_drain_restore_does_not_stop_healthy_sibling(self):
        checks = []

        def capture(upstreams):
            checks.append(upstreams["runtime"])
            if len(checks) == 3:
                self.marker.touch()

        output = self.supervise(capture, lambda name: name != "runtime" or len(checks) != 1)
        self.assertEqual(checks, [(58903, 58923), (58923,), (58903, 58923)])
        self.assertIn("DEGRADED: runtime", output)
        self.assertIn("RESTORED", output)

    def test_exited_replica_survives_only_with_live_sibling(self):
        checks = []

        def capture(upstreams):
            checks.append(upstreams["model"])
            if len(checks) == 1:
                self.children["model-2"].poll.return_value = 9
            else:
                self.marker.touch()

        self.supervise(capture)
        self.assertEqual(checks, [(58904, 58924), (58904,)])
        self.children["model"].poll.return_value = 8
        with self.assertRaisesRegex(run.Refused, "model exited"):
            run.alive(self.children, tolerate_one=True)
        self.children["model"].poll.return_value = None
        self.children["tool"].poll.return_value = 1
        with self.assertRaisesRegex(run.Refused, "tool exited"):
            run.alive(self.children, tolerate_one=True)

    def test_retirement_requires_healthy_sibling_and_only_targets_owned_child(self):
        controls = run.retire_markers(self.marker, self.ports)
        self.assertEqual(controls["runtime-2"].name, "turn.stop.runtime-2")
        self.assertNotIn("studio", controls)
        calls = []

        def capture(upstreams):
            calls.append(upstreams["model"])
            if len(calls) == 1:
                controls["model-2"].touch()
            elif len(calls) == 3:
                self.marker.touch()

        with patch.object(run, "request_shutdown") as close:
            self.supervise(capture)
            close.assert_called_once_with("model-2", self.children["model-2"])
        self.assertEqual(calls, [(58904, 58924), (58904,), (58904,)])
        self.assertFalse(run.retiring(controls, {"model-2"}, set()))
        controls["model"].touch()
        self.assertFalse(run.retiring(controls, {"model", "model-2"}, set()))

    def test_per_instance_rpc_keeps_existing_counts_and_trace_domain(self):
        message = b"domain rpc=model.embed from=runtime id=018d0f50-0368-4bdb-9ea4-6b525c103fee ok\n"
        trace = Mock()
        with patch.object(run, "CALLS", run.Counter()), patch.object(run, "INSTANCE_CALLS", run.Counter()):
            for name in ("model", "model-2"):
                run.diagnostics(name, io.BytesIO(message), trace)
            self.assertEqual(run.CALLS, {"runtime -> model / model.embed": 2})
            self.assertEqual(run.INSTANCE_CALLS["runtime -> model-2 / model.embed"], 1)
            self.assertTrue(all(args.args[0] == "model" for args in trace.receive.call_args_list))

    def test_render_unchanged_default_and_reload_only_on_membership_change(self):
        gateway = replicas.Gateway(self.root, self.root / "nginx.exe", {})
        pair = {"model": (58904, 58924)}
        self.assertEqual(gateway.render(58901), (replicas.EDGE / "routes.conf").read_text(encoding="utf8"))
        with patch.object(gateway, "control") as control:
            self.assertTrue(gateway.configure(pair))
            self.assertIn("127.0.0.1:58924;", gateway.routes.read_text())
            config = (self.root / "conf/nginx.conf").read_text()
            self.assertIn("master_process on;", config)
            self.assertIn("proxy_next_upstream off;", config)
            self.assertFalse(gateway.configure(pair))
            control.assert_called_once_with("-t")
            self.assertFalse(gateway.configure({"model": (58924,)}))
            control.assert_called_with("-s", "reload")
            self.assertNotIn("127.0.0.1:58904;", gateway.routes.read_text())
        for replacement in ({"bad": (58904,)}, {"model": (58901,)}, {"model": (0,)},
                            {"model": ()}, {"model": ("58924; include secret",)}):
            with self.assertRaises(ValueError):
                gateway.render(58901, replacement)


if __name__ == "__main__":
    unittest.main()
