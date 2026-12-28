"""Synthetic loopback agent. No third-party service or credentials. Optional isolated HTTP integration."""
import argparse
import json
import os
import statistics
import threading
import time
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace
from unittest.mock import patch

from evaluation_external import collect, decode, endpoint, manifest, request_body


def config(adapter="HTTP_JSON", parallel=1):
    return SimpleNamespace(alias="desk", revision="test-1", adapter=adapter, model="example",
                           parallel=parallel, timeout=3, max_tokens=128, refusal="UNKNOWN")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.seen.append(body)
        if self.path == "/redirect":
            self.send_response(307)
            self.send_header("Location", "/agent")
            self.end_headers()
            return
        if not self.path.startswith("/fast"):
            time.sleep(.018)
        if "messages" in body:
            data = dict(choices=[dict(message=dict(content="UNKNOWN"), finish_reason="stop")])
        else:
            data = dict(answer="OK", tools=[], tokens=7, costNano=50, abstained=False)
        raw = b"{}" if self.path == "/invalid" else json.dumps(data).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


class Case(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.server.request_queue_size = 32
        cls.url = "http://127.0.0.1:" + str(cls.server.server_port)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        self.server.seen = []
        self.data = dict(suiteId=str(uuid.uuid4()), cases=[dict(id="q1", inputs={}, message="query")])
        self.env = patch.dict(os.environ, CW_SOAK="isolated")
        self.env.start()
        self.addCleanup(self.env.stop)

    def test_restrict_origins_and_credentials(self):
        for url in ["http://example.test/a", "https://user@example.test/v1",
                    "https://example.test/v1?q=a", "https://example.test/api#route", self.url+"/api"]:
            with self.assertRaises(ValueError):
                endpoint(url, "example")
        self.assertEqual(endpoint("https://example.test/v1", "example")[1].path, "/v1")

    def test_reject_labels_duplicates_and_unavailable_inputs(self):
        with self.assertRaises(ValueError):
            decode(b'{"id":"q","id":"q"}')
        with self.assertRaises(ValueError):
            decode(b" " * 1048577)
        self.data["cases"][0]["expected"] = ["private"]
        with self.assertRaises(ValueError):
            manifest(json.dumps(self.data).encode())
        with self.assertRaises(ValueError):
            request_body(dict(message="ok", inputs={"x": "1"}), config("OPENAI_CHAT"))

    def test_protocols(self):
        data = manifest(json.dumps(self.data).encode())
        rows = collect(data, config(), self.url+"/agent", None)
        self.assertEqual(self.server.seen, [dict(message="query", inputs={})])
        self.assertTrue(rows["external"]["costKnown"])
        self.assertEqual(rows["traces"][0]["tokens"], 7)
        chat = collect(data, config("OPENAI_CHAT"), self.url+"/agent", None)
        self.assertTrue(chat["traces"][0]["abstained"])
        self.assertFalse(chat["external"]["tokensKnown"])
        self.assertNotIn("tools", chat["traces"][0])

    def test_no_redirect_and_no_retry(self):
        for path in ("/redirect", "/invalid"):
            result = collect(self.data, config(), self.url + path, None)
            self.assertEqual(result["traces"][0]["status"], "failed")
        self.assertEqual(len(self.server.seen), 2)

    def test_parallel_bounded(self):
        with self.assertRaises(ValueError):
            collect(self.data, config(parallel=9), self.url+"/agent", None)

    @unittest.skipUnless(os.getenv("CW_EXTERNAL_BENCH") == "1", "opt in to timing")
    def test_benchmark(self):
        self.data["cases"] = [dict(id="q"+str(i), message="test", inputs={}) for i in range(12)]
        times = {1: [], 2: [], 4: []}
        for keys in [(1,2,4),(2,4,1),(4,1,2),(4,2,1),(2,1,4),(1,4,2)]:
            for n in keys:
                start = time.perf_counter_ns()
                result = collect(self.data, config(parallel=n), self.url+"/agent", None)
                times[n].append(round((time.perf_counter_ns()-start)/1e6, 2))
                self.assertEqual([r["id"] for r in result["traces"]], [q["id"] for q in self.data["cases"]])
                self.assertTrue(all(r["status"] == "completed" for r in result["traces"]))
        for n, rows in times.items():
            print("parallel", n, rows, "medianMs", round(statistics.median(rows), 2))

    @unittest.skipUnless(os.getenv("CW_EXTERNAL_INTEGRATION") == "1", "isolated CloudWeave only")
    def test_integration(self):
        from evaluation_check import Client, local_environment
        from evaluation_live import make_suite, wait
        port, tokens = local_environment()
        admin = Client(port, tokens[0])
        self.data["suiteId"] = make_suite(admin, [dict(id="q1", message="query", expected=["OK"])])
        bundle = collect(self.data, config(), self.url+"/agent", None)
        body = dict(name="external synthesis", priority=0, **bundle)
        key = uuid.uuid4().hex
        job = admin.submit(body, key=key)
        self.assertEqual(admin.submit(body, key=key)["id"], job["id"])
        report = wait(admin, job)
        self.assertTrue(report["report"]["passed"])
        self.assertEqual(report["job"]["mode"], "REPLAY")
        self.assertEqual(report["job"]["external"], bundle["external"])
        admin.submit(dict(body, external=dict(bundle["external"], alias="https://x")), expect=400)
        rev2 = dict(body, external=dict(bundle["external"], revision="test-2"))
        admin.submit(rev2, key=key, expect=409)
        new = wait(admin, admin.submit(rev2))["job"]
        path = "/jobs/" + new["id"] + "/compare?baseline="
        self.assertTrue(admin.call(path + job["id"])["passed"])
        plain = wait(admin, admin.submit(dict(body, external=None)))["job"]
        admin.call(path + plain["id"], expect=409)
        admin.call("/jobs", dict(body, agentKey="test", traces=None), key=uuid.uuid4().hex, expect=400)
        Client(port,tokens[1]).call("/jobs/"+job["id"], expect=403)
        Client(port,tokens[2]).call("/jobs/"+job["id"], expect=404)


if __name__ == "__main__":
    unittest.main()
