"""Local lab. Fixed work per comparison, real HTTP and SSE with a synthetic local chat model."""
from concurrent.futures import ThreadPoolExecutor
import json
import math
import statistics
from time import perf_counter
from uuid import uuid4

from access_check import finish
from evaluation_check import local_environment
from resilience_check import app, model
from smoke import ADMIN, BASE, request


def timed(agent):
    def one(_):
        started = perf_counter()
        run = request('/v1/agents/'+agent+'/runs', dict(message="synthetic"),
                      status=202, **{'Idempotency-Key':uuid4().hex})
        admitted = perf_counter()
        finish(ADMIN, run)
        end = perf_counter()
        return [round(1000*(t-started), 2) for t in (admitted, end)]
    return one


def sample(pool, operation, concurrency, count):
    def lane(_):
        return [operation(i) for i in range(count//concurrency)]
    start = perf_counter()
    values = [row for lane in pool.map(lane, range(concurrency)) for row in lane]
    elapsed = perf_counter()-start
    def summary(data):
        return dict(p50=statistics.median(data), p95=sorted(data)[math.ceil(len(data)*.95)-1])
    return dict(concurrency=concurrency, completed=len(values), perSecond=round(len(values)/elapsed, 3),
                ms=[summary(v) for v in zip(*values)], samples=values)


if __name__ == '__main__':
    local_environment()
    assert BASE in ('http://127.0.0.1:18357','http://127.0.0.1:18358')
    ref = model('ok')
    agent = app('remediation-chat',ref,None)
    operation = timed(agent)
    with ThreadPoolExecutor(8) as pool:
        sample(pool, operation, 4, 16)
        runs = [sample(pool, operation, c, 48) for c in (4,8,8,4)]
    print(json.dumps(dict(warmup=16,model='lab/ok',transport='fresh urllib requests with SSE to terminal',
                          metrics=['admission ms','complete ms'],agent=agent,runs=runs)))
