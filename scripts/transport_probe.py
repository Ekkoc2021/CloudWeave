"""Synthetic HTTP/1.1 probe. Run only inside cw19-test or via the two lab loopback forwards."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import math
import sys
import threading
import time
import uuid

LABS = {
    "bridge": (("cw19-a", 8186), ("cw19-b", 8186)),
    "forward": (("127.0.0.1", 18187), ("127.0.0.1", 18188)),
}
CODES = {"RPM_LIMIT", "QPS_LIMIT", "CLUSTER_LIMIT", "RATE_LIMITED"}


class Failure(Exception):
    pass


class Client:
    def __init__(self, path, token, keep):
        self.origins = LABS[path]
        self.headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
        self.keep = keep
        self.local = threading.local()

    def send(self, origin, url, payload=None, idem=None, expected=200):
        headers = self.headers.copy()
        if idem:
            headers["Idempotency-Key"] = idem
        if not self.keep:
            headers["Connection"] = "close"
        if not hasattr(self.local, "pool"):
            self.local.pool = [http.client.HTTPConnection(*dest, timeout=35) for dest in self.origins]
        conn = self.local.pool[origin]
        try:
            conn.request("GET" if payload is None else "POST", url,
                         None if payload is None else json.dumps(payload).encode(), headers)
            response = conn.getresponse()
            data = response.read()
            if response.status != expected:
                code = str(response.status)
                if response.status == 429:
                    reason = json.loads(data).get("code")
                    code += "/" + (reason if reason in CODES else "OTHER")
                raise Failure(code)
            if url.endswith("/events"):
                events = [json.loads(line[6:])["type"] for line in data.splitlines()
                          if line.startswith(b"data: ")]
                ids = [int(line[4:]) for line in data.splitlines() if line.startswith(b"id: ")]
                if not events or events.count("run.completed") != 1 or events[-1] != "run.completed":
                    raise Failure("terminal")
                if ids != list(range(1, len(events)+1)):
                    raise Failure("sequence")
                return response.getheader("X-CW-Replay", "-") == "inline"
            return json.loads(data)
        except Exception:
            conn.close()
            raise
        finally:
            if not self.keep:
                conn.close()


class StartBudget:
    """Space admissions, never send a catch-up burst. Local to one synthetic sender."""

    def __init__(self, rate):
        self.interval = 1.0 / rate
        self.lock = threading.Lock()
        self.next = 0.0

    def wait(self):
        with self.lock:
            delay = self.next - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            self.next = time.perf_counter() + self.interval


def sample(client, key, n, slots, budget):
    start = time.perf_counter()
    first = n % 2
    with slots:
        try:
            if budget is not None:
                budget.wait()
            idem = uuid.uuid4().hex
            run = client.send(first, "/v1/agents/"+key+"/runs",
                              {"message": "合成验收 测试专线 "+idem[:8]}, idem, 202)
            accepted = time.perf_counter()
            url = "/v1/runs/"+run["runId"]
            inline = client.send(1-first, url+"/events")
            delivered = time.perf_counter()
            result = client.send(first, url)
            end = time.perf_counter()
            if (run["agentKey"] != key or result["runId"] != run["runId"]
                    or result["status"] != "completed" or result["answer"] != "OK [1]"):
                raise Failure("readback")
            return [first, "ok", *[round(t*1000, 2) for t in
                    (end-start, accepted-start, delivered-accepted, end-delivered)], int(inline)]
        except Exception as exc:
            return [first, str(exc) if isinstance(exc, Failure) else type(exc).__name__,
                    round((time.perf_counter()-start)*1000, 2)]


def probe(token, key, path, mode, count):
    if not key.startswith("transport-") or not 1 <= count <= 2048:
        raise ValueError("use a synthetic agent and a bounded request count")
    rates = {"pace45": 45, "pace80": 80}
    budget = StartBudget(rates[mode]) if mode in rates else None
    clients = {"pace45": 8, "pace80": 8, "keep8": 8, "short16": 16, "bound16": 16, "short12": 12}[mode]
    client = Client(path, token, not mode.startswith("short"))
    slots = threading.Semaphore(12 if mode == "bound16" else clients)
    with ThreadPoolExecutor(clients) as pool:
        start = time.perf_counter()
        rows = list(pool.map(lambda n: sample(client, key, n, slots, budget), range(count)))
        elapsed = time.perf_counter()-start
    good = [r for r in rows if r[1] == "ok"]
    p95 = [sorted(r[i] for r in good)[math.ceil(.95*len(good))-1] for i in (2,3,4,5)] if good else []
    return dict(path=path, mode=mode, seconds=round(elapsed,6), outcomes=Counter(r[1] for r in rows),
                p95=p95, rps=round(len(good)/elapsed,2), inline=sum(r[6] for r in good), samples=rows)


if __name__ == "__main__":
    args = json.load(sys.stdin)
    if args.pop("lab") != "isolated":
        raise SystemExit("requires isolated lab")
    print(json.dumps(probe(**args), separators=(",", ":")))
