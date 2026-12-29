"""Closed-loop, read-only load probe for the authorized isolated loopback fixture.

Run with --self-test for a mock-only check. Otherwise local_environment() enforces
the fixture credentials and URL. No redirects, request retries or response logging.
"""
import argparse
from array import array
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from http.client import HTTPConnection, HTTPException
import json
import math
import sys
import threading
import time

from evaluation_check import ROOT, local_environment


SECOND = 1_000_000_000
PATHS = {"studies": "/studies", "modules": "/studies/modules", "plans": "/plans"}
CYCLE = ("studies", "modules", "studies", "plans")
MAX_RESPONSE = 4 * 1024 * 1024


class Samples:
    """Owned by one worker during collection. Keep numbers only, never response payloads."""

    def __init__(self):
        self.latency = array("Q")
        self.routes = Counter()
        self.failures = Counter()

    def record(self, route, elapsed_ns, error):
        self.latency.append(elapsed_ns)
        self.routes[route] += 1
        if error:
            self.failures[error] += 1

    def merge(self, other):
        self.latency.extend(other.latency)
        self.routes.update(other.routes)
        self.failures.update(other.failures)

    def report(self, duration_ns):
        values = sorted(self.latency)
        n = len(values)
        errors = sum(self.failures.values())

        def percentile(p):
            if not n:
                return None
            return round(values[(p * n + 99) // 100 - 1] / 1_000_000, 4)

        return dict(seconds=duration_ns / SECOND, requests=n, errors=errors,
                    rps=round(n * SECOND / duration_ns, 3),
                    successRps=round((n - errors) * SECOND / duration_ns, 3),
                    p50Ms=percentile(50), p95Ms=percentile(95), p99Ms=percentile(99),
                    maxMs=percentile(100), byRoute=dict(self.routes),
                    errorTypes=dict(self.failures))


def request(connection, route, headers):
    try:
        connection.request("GET", ROOT + PATHS[route], headers=headers)
        response = connection.getresponse()
        body = response.read(MAX_RESPONSE + 1)
        if len(body) > MAX_RESPONSE or response.length:
            connection.close()
            return "invalid_length"
        if response.status != 200:
            return "http_" + str(response.status)
        # Keep client decoding cost out of the saturation run. These endpoints
        # return two arrays and one page object, whose schema is checked elsewhere.
        if response.getheader("Content-Type", "").split(";")[0].strip().lower() != "application/json":
            return "non_json"
        if not body.lstrip().startswith(b"{" if route == "plans" else b"["):
            return "shape"
        return None
    except (OSError, HTTPException):
        connection.close()
        return "transport"


def run_group(port, token, workers, duration_ns, width_ns, mode, factory=HTTPConnection):
    # Offset each worker's cycle, so concurrent clients need not issue the same GET.
    headers = {"Authorization": "Bearer " + token, "Accept": "application/json",
               "Connection": "keep-alive"}
    count = (duration_ns + width_ns - 1) // width_ns
    epoch = 0

    def start():
        nonlocal epoch
        epoch = time.monotonic_ns()

    barrier = threading.Barrier(workers, action=start, timeout=15)

    def collect(worker):
        windows = [Samples() for _ in range(count)]
        conn = factory("127.0.0.1", port, timeout=12)
        try:
            barrier.wait()
            index = worker
            while True:
                begin = time.monotonic_ns()
                offset = begin - epoch
                if offset >= duration_ns:
                    break
                route = CYCLE[index % len(CYCLE)]
                error = request(conn, route, headers)
                windows[offset // width_ns].record(route, time.monotonic_ns() - begin, error)
                index += 1
            return windows, time.monotonic_ns()
        finally:
            conn.close()

    with ThreadPoolExecutor(max_workers=workers) as pool:
        parts = list(pool.map(collect, range(workers)))
    windows, total = [], Samples()
    for i in range(count):
        bucket = Samples()
        for data, _ in parts:
            bucket.merge(data[i])
        total.merge(bucket)
        offset = i * width_ns
        windows.append(dict(startSecond=offset / SECOND,
                            **bucket.report(min(width_ns, duration_ns - offset))))
    return dict(mode=mode, workers=workers, **total.report(duration_ns), windows=windows,
                drainMs=round(max(0, max(end for _, end in parts) - epoch - duration_ns) / 1e6, 3))


def seconds(raw):
    value = float(raw)
    if not math.isfinite(value) or not 0 <= value <= 3600:
        raise argparse.ArgumentTypeError("duration outside 0..3600 seconds")
    return round(value * SECOND)


def self_test():
    """No sockets, server or fixture credentials required."""
    from unittest.mock import Mock, patch

    if not __debug__:
        raise SystemExit("Run without -O")
    with patch.dict("os.environ", {"CW_SOAK": "isolated", "CW_TEST_URL": "http://example:80"},
                    clear=True):
        try:
            local_environment()
        except SystemExit:
            pass
        else:
            raise AssertionError("loopback guard")

    bucket = Samples()
    assert bucket.report(SECOND)["p50Ms"] is None
    for n in range(1, 101):
        bucket.record("studies", n * 1_000_000, "transport" if n == 100 else None)
    stats = bucket.report(2 * SECOND)
    assert [stats[k] for k in ("requests", "errors", "p50Ms", "p95Ms", "p99Ms", "maxMs",
                               "rps", "successRps")] == [100, 1, 50, 95, 99, 100, 50, 49.5]

    conn = Mock()
    res = conn.getresponse.return_value
    res.length = 0
    res.status = 302
    res.read.return_value = b"[]"
    assert request(conn, "studies", {}) == "http_302" and conn.request.call_count == 1
    res.status = 200
    res.getheader.return_value = "application/json;charset=UTF-8"
    assert request(conn, "plans", {}) == "shape"
    res.length = 4
    assert request(conn, "modules", {}) == "invalid_length"
    conn.request.side_effect = TimeoutError()
    assert request(conn, "studies", {}) == "transport" and conn.close.call_count == 2

    class Fake:
        connections = 0

        def __init__(self, host, port, timeout):
            assert host == "127.0.0.1" and port == 1 and timeout == 12
            Fake.connections += 1
            self.step = None

        def request(self, method, path, headers):
            assert method == "GET" and path in {ROOT + p for p in PATHS.values()}
            self.path = path

        def getresponse(self):
            return self

        status, length = 200, 0

        def getheader(self, *args):
            return "application/json"

        def read(self, *args):
            if self.path.endswith("/plans"):
                return b'{"secret":"fixture"}'
            return b'["fixture"]'

        def close(self):
            pass

    group = run_group(1, "fixture", 2, 55_000_000, 20_000_000, "test", Fake)
    assert Fake.connections == 2 and not group["errors"] and group["requests"] > 8
    assert sum(x["requests"] for x in group["windows"]) == group["requests"]
    assert [x["seconds"] for x in group["windows"]] == [.02, .02, .015]
    assert "fixture" not in json.dumps(group)
    assert set(group["byRoute"]) == set(PATHS)
    print("PASS loopback guard, mock-only GET, keepalive, errors, windows, percentiles, redaction")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=seconds, default=10 * SECOND,
                        help="seconds per worker level, 0 skips the sweep")
    parser.add_argument("--workers", default="1,4,8", help="comma-separated concurrency levels")
    parser.add_argument("--soak", type=seconds, default=180 * SECOND,
                        help="seconds for the final eight-worker run, 0 skips it")
    parser.add_argument("--window", type=seconds, default=10 * SECOND)
    parser.add_argument("--output", help="create a new JSON file exclusively, default stdout")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return
    try:
        levels = [int(x) for x in args.workers.split(",")]
    except ValueError:
        parser.error("workers must be a comma-separated list of integers")
    if (not levels or len(set(levels)) != len(levels)
            or min(levels) < 1 or max(levels) > 8):
        parser.error("choose distinct worker levels between 1 and 8")
    if (max(args.seconds, args.soak) < 1 or args.window < 1_000_000
            or max(args.seconds, args.soak) > 3600 * args.window):
        parser.error("select an active run and at most 3600 windows, each at least 1 ms")
    port, tokens = local_environment()
    schedule = [("sweep", n, args.seconds) for n in levels] if args.seconds else []
    if args.soak:
        schedule.append(("soak", 8, args.soak))
    output = open(args.output, "x", encoding="utf8") if args.output else nullcontext(sys.stdout)
    with output as stream:
        results = []
        for mode, workers, duration in schedule:
            group = run_group(port, tokens[0], workers, duration, args.window, mode)
            results.append(group)
            print(mode, workers, "requests", group["requests"], "errors", group["errors"],
                  "rps", group["rps"], "p99Ms", group["p99Ms"], file=sys.stderr, flush=True)
        json.dump(dict(schema=1, mix=dict(Counter(CYCLE)), windowSeconds=args.window / SECOND,
                       attribution="request start; all attempts, including errors; nearest rank",
                       runs=results), stream, ensure_ascii=True, indent=2, allow_nan=False)
        stream.write("\n")
    if any(g["errors"] or not g["requests"] for g in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
