"""Offline tests only: no JVM, Nginx, network, real credentials or database."""
import base64
import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import run


class LocalTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.roles = {d: str(i) * 32 for i, d in enumerate(run.DOMAINS)}
        self.write("roles.json", self.roles)
        for i, (ledger, _) in enumerate(run.LEDGERS.values(), 7):
            (self.home / (ledger + ".pw")).write_text(str(i) * 64, encoding="ascii")
        self.config = {"application": "app.json", "roles": "roles.json", "reservation": ".",
                       "nacos": {"username": "stub", "password": "fake-value"}}
        self.source = {"CW_CLUSTER_NAMESPACE": "rehearsal", "CW_CHAT_KEY": "dummy", "CW_EMBED_KEY": "dummy", "cw": {
            "model-pools": {"vault-key": "synthetic-only", "groups": []},
            "inference": {"backends": [{"url": "http://127.0.0.1:18081"}]},
            "redis": {"password": "stub"}, "rocket": {"nameserver": "127.0.0.1:9876"},
            "mcp": {"servers": [{"endpoint": "http://127.0.0.1:18080/mcp"}]},
        }}
        self.write("app.json", self.source)
        self.args = SimpleNamespace(config=self.write("config.json", self.config), nginx=None, check=False,
                                    timeout=1, stop_file=None)
        self.marker = self.home / "domains.stop"

    def write(self, name, data):
        path = self.home / name
        path.write_text(json.dumps(data), encoding="utf-8")
        return path

    def test_isolated_configuration_and_per_run_signatures(self):
        from cryptography.hazmat.primitives.serialization import load_der_private_key, load_der_public_key
        first, second = run.keys(), run.keys()
        inputs = run.settings(self.args.config)
        for d in run.DOMAINS:
            app = run.configure(d, self.home, first[d], inputs)
            cw = app["cw"]
            self.assertEqual(app["CW_DB_USER"], "cw_split87_" + d)
            self.assertEqual(app["CW_DB_PASSWORD"], self.roles[d])
            self.assertEqual(app["server"]["address"], "127.0.0.1")
            self.assertEqual(app["dubbo"]["application"]["register-mode"], "interface")
            self.assertEqual(app["dubbo"]["protocol"]["port"], run.PORTS[d][1])
            self.assertEqual(app["seata"]["enabled"], d in run.LEDGERS)
            self.assertEqual("reservation" in cw, d in run.LEDGERS)
            if d in run.LEDGERS:
                self.assertEqual(cw["reservation"]["username"], run.LEDGERS[d][0])
                self.assertFalse(app["seata"]["enable-auto-data-source-proxy"])
            self.assertEqual(bool(cw["mcp"]["servers"]), d not in ("model", "iam", "knowledge"))
            self.assertEqual("model-pools" in cw, d == "model")
            self.assertEqual(bool(cw["inference"]["backends"]), d == "model")
            self.assertEqual(bool(app["CW_CHAT_KEY"]), d == "model")
            self.assertEqual(bool(app["CW_EMBED_KEY"]), d == "model")
            self.assertEqual(set(cw["rpc"]), {"peers", "private"})
            self.assertNotEqual(first[d]["private"], second[d]["private"])
            peers = dict(pair.split("=", 1) for pair in first[d]["peers"].split(","))
            self.assertEqual(set(peers), set(run.DOMAINS))
            private = load_der_private_key(base64.b64decode(first[d]["private"]), password=None)
            load_der_public_key(base64.b64decode(peers[d])).verify(private.sign(b"local"), b"local")
        self.assertNotIn("rpc", inputs[0]["cw"])

    def test_read_only_pilot_conflict_detected_before_jvm_start(self):
        def targets(project, url):
            return {"destinations": [{"project": project, "url": url}]}

        inquiry = targets("pilot", "http://127.0.0.1/status")
        for destination in (targets("pilot", "http://127.0.0.1:18191/tickets"),
                            targets("isolated", "http://127.0.0.1:80/tickets")):
            with self.assertRaises(run.Refused):
                run.check_ticket_destinations({"inquiries": inquiry, "tickets": destination})
        run.check_ticket_destinations({"inquiries": inquiry,
                                       "tickets": targets("isolated", "http://127.0.0.1:18191/tickets")})

    def test_invalid_or_remote_settings(self):
        for bad in ({"redis": {"host": "0.0.0.0", "password": "stub"}},
                    {"rocket": {"nameserver": "192.0.2.1:9876"}}, {"rpc": {"iam": "direct"}},
                    {"inference": {"backends": [{"url": "http://127.0.0.1@example.invalid"}]}}):
            self.write("app.json", {**self.source, "cw": {**self.source["cw"], **bad}})
            with self.assertRaises(run.Refused):
                run.settings(self.args.config)

    def test_duplicate_passwords(self):
        self.write("roles.json", {**self.roles, "studio": self.roles["iam"]})
        with self.assertRaises(run.Refused):
            run.settings(self.args.config)

    def test_online_secret_is_scoped_to_exactly_one_eligible_service(self):
        values = {d: chr(97 + i) * 36 for i, d in enumerate(run.ONLINE_DOMAINS)}
        self.write("online.json", values)
        self.write("config.json", {**self.config, "online": "online.json"})
        inputs = run.settings(self.args.config)
        for d in run.DOMAINS:
            app = run.configure(d, self.home, {}, inputs)
            found = {owner for owner, secret in values.items() if secret in json.dumps(app)}
            self.assertEqual(found, {d} if d in values else set())
            if d in values:
                pool = app["cw"]["online"]
                self.assertEqual(pool["url"], app["CW_DB_URL"] + "_online")
                self.assertEqual(pool["username"], "cw_split87_online_" + d)
                self.assertTrue(pool["enabled"])
            else:
                self.assertNotIn("online", app["cw"])
        for bad in ({**values, "tool": self.roles["iam"]}, {"tool": values["tool"]},
                    {**values, "runtime": values["model"]}, {**values, "iam": "x"*32}):
            self.write("online.json", bad)
            with self.assertRaises(run.Refused):
                run.settings(self.args.config)

    def isolated_files(self):
        online = {"runtime": self.roles["runtime"], "knowledge": "k"*40, "model": "m"*40}
        self.write("online.json", online)
        config = {**self.config, "database": "cw_schema_118a", "online": "online.json",
                  "ledgerPrefix": "cw_schema_118a", "isolated": True}
        self.write("config.json", config)
        for name, digit in (("r", "a"), ("m", "b")):
            (self.home / ("cw_schema_118a_" + name + ".pw")).write_text(digit * 64, encoding="ascii")
        return online, config

    def test_isolated_runtime_primary_and_role_scoping(self):
        online, _ = self.isolated_files()
        inputs = run.settings(self.args.config)
        self.assertIn("Nacos gRPC", inputs.deps)
        self.assertEqual(len(inputs.passwords), 12)
        self.assertEqual(len(set(inputs.passwords.values())), 11)
        for domain in run.DOMAINS:
            app = run.configure(domain, self.home / domain, {}, inputs)
            cw = app["cw"]
            self.assertTrue(cw["isolated"]["enabled"])
            self.assertEqual(app["dubbo"]["registry"]["address"], "nacos://127.0.0.1:18848")
            self.assertEqual(app["CW_DB_PASSWORD"], self.roles[domain])
            user = "cw_schema_118a" + ("_online" if domain == "runtime" else "") + "_" + domain
            self.assertEqual(app["CW_DB_USER"], user)
            found = {name for name, secret in online.items() if secret in json.dumps(app)}
            self.assertEqual(found, {domain} if domain in online else set())
            if domain in online:
                pool = cw["online"]
                self.assertEqual(pool["username"], "cw_schema_118a_online_" + domain)
                self.assertEqual(pool["url"], "jdbc:postgresql://127.0.0.1:58487/cw_schema_118a_online")
                self.assertEqual(pool["url"] == app["CW_DB_URL"], domain == "runtime")
            else:
                self.assertNotIn("online", cw)
            if domain in run.LEDGERS:
                ledger = cw["reservation"]
                suffix = "_r" if domain == "runtime" else "_m"
                self.assertEqual(ledger["username"], "cw_schema_118a" + suffix)
                self.assertTrue(ledger["url"].endswith("/" + ledger["username"]))
                self.assertNotIn(("b" if domain == "runtime" else "a") * 64, json.dumps(app))
            else:
                self.assertNotIn("reservation", cw)

    def test_discovery_and_signing_cannot_be_bypassed(self):
        _, config = self.isolated_files()
        keys = run.keys()
        inputs = run.settings(self.write("config.json", config))
        for domain in run.DOMAINS:
            app = run.configure(domain, self.home, keys[domain], inputs)
            self.assertTrue(app["dubbo"]["registry"]["address"].startswith("nacos://127.0.0.1:"))
            self.assertEqual(set(keys[domain]), {"private", "peers"})
            self.assertEqual(app["cw"]["rpc"], keys[domain])
        del config["nacos"]
        with self.assertRaises(run.Refused):
            run.settings(self.write("config.json", {**config, "direct": True}))

    def test_mode_mismatch_and_reused_logins_are_rejected(self):
        online, config = self.isolated_files()
        for replacement in ({"isolated": "true"}, {"direct": "yes"}, {"isolated": False},
                            {"ledgerPrefix": "../bad"}, {"database": "cw_schema_118a_online"}):
            with self.subTest(replacement=replacement), self.assertRaises(run.Refused):
                run.settings(self.write("config.json", {**config, **replacement}))
        with self.assertRaises(run.Refused):
            run.settings(self.write("config.json", {k: v for k, v in config.items() if k != "online"}))
        self.write("config.json", config)
        for bad in ({**online, "runtime": "r"*40}, {**online, "tool": "t"*40},
                    {**online, "knowledge": self.roles["iam"]}, {**online, "model": "a"*64}):
            self.write("online.json", bad)
            with self.assertRaises(run.Refused):
                run.settings(self.args.config)

    def test_rpc_summary_preserves_action_case_and_ignores_unknown_callers(self):
        body = b"domain rpc=runtime.examResults from=studio id=018d0f50-0368-4bdb-9ea4-6b525c103fee ok\n"
        with patch.object(run, "CALLS", run.Counter()):
            run.diagnostics("runtime", io.BytesIO(body + body.replace(b"studio", b"external")
                                                 + body.replace(b" ok", b" failed")))
            self.assertEqual(run.CALLS, {"studio -> runtime / runtime.examResults": 1})

    def test_refuse_busy_port_before_other_checks(self):
        with patch.object(run.socket, "socket") as factory, patch.object(run, "reachable") as probe:
            factory.return_value.__enter__.return_value.bind.side_effect = OSError()
            with self.assertRaisesRegex(run.Refused, "58901"):
                run.preflight({}, None)
            probe.assert_not_called()

    def test_no_inherited_secrets_or_log_body(self):
        with patch.dict(run.os.environ, {"CW_DB_PASSWORD": "x", "JAVA_TOOL_OPTIONS": "x",
                                         "SPRING_APPLICATION_JSON": "x", "PATH": "ok"}, clear=True):
            self.assertEqual(run.environment(), {"PATH": "ok"})
        sink = io.StringIO()
        with contextlib.redirect_stderr(sink):
            run.diagnostics("iam", io.BytesIO(b"PSQLException: password=unknown\nprivate-key\n"))
        self.assertEqual(sink.getvalue(), "iam: check PostgreSQL\n")

    def test_partial_launch_unwinds(self):
        owned = Mock()
        owned.poll.return_value = None

        def launch(children, name, folder, command, env):
            self.assertNotIn("fake-value", " ".join(command))
            if name == "studio":
                raise OSError()
            children[name] = owned

        with patch.object(run, "preflight", return_value=("java", dict.fromkeys(run.DOMAINS, "stub.jar"))), \
                patch.object(run, "request_shutdown") as close, \
                patch.object(run, "spawn", side_effect=launch), patch.object(run.STOP, "wait"):
            with self.assertRaises(OSError):
                run.run(self.args)
        close.assert_called_once_with("iam", owned)
        owned.wait.assert_called_once()
        self.assertEqual(list(self.home.glob("cw-local-*")), [])

    def test_timeout_and_early_exit(self):
        with patch.object(run, "ready", return_value=False):
            with self.assertRaisesRegex(run.Refused, "Not ready"):
                run.supervise({}, 0, None, self.marker)
        exited = Mock()
        exited.poll.return_value = 1
        with self.assertRaisesRegex(run.Refused, "iam exited"):
            run.supervise({"iam": exited}, 5, None, self.marker)
        run.stop({"iam": exited})
        exited.terminate.assert_not_called()

    def test_ready_requires_http_up_and_triple(self):
        with patch.object(run.http.client, "HTTPConnection") as client, patch.object(run, "reachable") as triple:
            response = client.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = b'{"status":"DOWN"}'
            self.assertFalse(run.ready("iam"))
            response.read.return_value = b'{"status":"UP"}'
            triple.return_value = False
            self.assertFalse(run.ready("iam"))
            triple.return_value = True
            self.assertTrue(run.ready("iam"))

    def test_only_escalate_after_shutdown_timeout(self):
        proc = Mock()
        proc.poll.return_value = None
        proc.wait.side_effect = [subprocess.TimeoutExpired("java", 40), 0]
        with patch.object(run, "request_shutdown") as close, contextlib.redirect_stderr(io.StringIO()):
            run.stop({"iam": proc})
        close.assert_called_once_with("iam", proc)
        proc.kill.assert_called_once()

    def test_marker_stops_only_owned_jvms_and_blocks_relaunch(self):
        children = {}

        def launch(active, name, folder, command, env):
            proc = Mock()
            proc.poll.return_value = None
            children[name] = active[name] = proc
            if len(active) == 7:
                self.marker.touch()

        with patch.object(run, "preflight", return_value=("java", dict.fromkeys(run.DOMAINS, "stub.jar"))), \
                patch.object(run, "spawn", side_effect=launch), patch.object(run.STOP, "wait"), \
                patch.object(run, "request_shutdown") as close, patch.object(run, "ready") as ready:
            run.run(self.args)
            self.assertEqual(len(children), 7)
            self.assertEqual(close.call_count, 7)
            ready.assert_not_called()
            with self.assertRaisesRegex(run.Refused, "Stop marker"):
                run.run(self.args)
            self.assertTrue(self.marker.exists())

    def test_multi_launch_reuses_domain_jar_and_identity_only_inside_this_run(self):
        launched = {}
        self.args.replica = ["runtime", "model"]
        self.args.rpc_report = self.home / "aggregate.json"
        marker = self.home / "domains.stop.model-2"
        marker.touch()
        with self.assertRaisesRegex(run.Refused, "retirement marker"):
            run.run(self.args)
        marker.unlink()

        def launch(active, name, folder, command, env):
            proc = Mock()
            proc.poll.return_value = None
            active[name] = proc
            app = json.loads(env["SPRING_APPLICATION_JSON"])
            launched[name] = app
            self.assertEqual(folder.name, name)
            self.assertEqual(command[-1], run.replicas.owner(name) + ".jar")
            self.assertEqual(int(env["CW_PORT"]), run.INSTANCE_PORTS[name][0])
            self.assertNotIn(app["cw"]["rpc"]["private"], " ".join(command))
            if len(active) == 9:
                self.marker.touch()

        jars = {name: name + ".jar" for name in run.DOMAINS}
        with patch.object(run, "preflight", return_value=("java", jars)), \
                patch.object(run, "spawn", side_effect=launch), patch.object(run.STOP, "wait"), \
                patch.object(run, "request_shutdown") as close:
            run.run(self.args)
        self.assertEqual(close.call_count, 9)
        self.assertEqual(set(launched), set(run.INSTANCE_PORTS))
        self.assertEqual(launched["model"]["cw"]["rpc"], launched["model-2"]["cw"]["rpc"])
        self.assertNotEqual(launched["runtime-2"]["cw"]["rpc"], launched["model-2"]["cw"]["rpc"])
        self.assertFalse(launched["runtime-2"]["CW_CHAT_KEY"])
        self.assertEqual(set(json.loads(self.args.rpc_report.read_text())), {"completedRpc", "instanceRpc"})


if __name__ == "__main__":
    unittest.main()
