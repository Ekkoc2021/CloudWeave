"""Three delivery paths and three gate operations. Closed loop, one caller, synthetic model_fixture."""
import argparse
import json
import math
import time
import uuid
from pathlib import Path

from deployment_check import config, publish, save
from evaluation_check import Client, local_environment
from evaluation_live import make_suite, wait
from resilience_check import model
from smoke import TAG, request


def measure(fn):
    started = time.perf_counter()
    fn()
    return round((time.perf_counter() - started) * 1000, 2)


def summarize(rows):
    values = sorted(rows)
    return {k: values[math.ceil(len(values) * k / 100) - 1] for k in (50, 95)}


def delivery(root, channel):
    headers = {"Idempotency-Key": uuid.uuid4().hex}
    body = dict(message="Synthetic circuit QA")
    if channel == "async":
        run = request(root + "/runs", body, status=202, **headers)
        path = "/v1/runs/" + run["runId"]
        events = request(path + "/events")
        result = request(path + "/result")
        assert run["runId"] == result["run"]["runId"]
    elif channel == "sse":
        events = request(root + "/invoke?stream=true", body, **headers)
        result = events[-1]["result"]
    else:
        events = None
        result = request(root + "/invoke?stream=false", body, **headers)
    if events:
        assert events[-1]["type"] == "run.completed"
        assert sum(e["type"] == "run.completed" for e in events) == 1
    assert result["run"]["status"] == "completed" and result["run"]["answer"] == "OK [1]"


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("output", type=Path)
    args = cli.parse_args()
    port, tokens = local_environment()
    assert not args.output.exists()
    client = Client(port, tokens[0])
    ref = model("ok")
    key = "compare-" + TAG
    root = "/v1/agents/" + key
    path = "/admin/agents/" + key
    gate = path + "/regression"
    spec = dict(config(ref), apiOutput=dict(mode="AUTO", reasoning="OFF", steps="STREAM",
                                          answer="STREAM", reasoningMembers=[]))
    save(path, 0, spec)
    publish(path, 1, 0)
    modes = ["json", "sse", "async"]
    rows = {name: [] for name in modes + ["state", "reuse", "live"]}
    for i in range(-3, 24):
        for j in range(3):
            choice = modes[(i + j) % 3]
            elapsed = measure(lambda: delivery(root, choice))
            if i >= 0:
                rows[choice].append(elapsed)
    suite = make_suite(client, [dict(id="sample", message="Synthetic circuit QA", expected=["OK"])])
    request(gate, dict(expectedRevision=0, enabled=True, suiteId=suite, maxAgeMinutes=30), "PUT")
    jobs = set()
    for i in range(13):
        save(path, i + 1, dict(spec, description="candidate " + str(i)))
        body = dict(expectedRevision=1, revision=i + 2, expectedDeploymentVersion=1)

        def start():
            job = request(gate + "/run", body)["jobId"]
            assert job not in jobs
            jobs.add(job)
            assert wait(client, {"id": job})["report"]["passed"]
            return job

        def reuse():
            state = request(gate + "/run", body)
            assert state["state"] == "PASSED" and state["jobId"] == current

        def read():
            state = request(gate)
            assert state["state"] == "PASSED" and state["jobId"] == current

        before = time.perf_counter()
        current = start()
        fresh = round((time.perf_counter() - before) * 1000, 2)
        lookup, cached = measure(read), measure(reuse)
        if i:
            rows["live"].append(fresh)
            rows["state"].append(lookup)
            rows["reuse"].append(cached)
    assert len(jobs) == 13
    metrics = {key: summarize(ms) for key, ms in rows.items()}
    print(metrics)
    result = dict(synthetic=True, singleCaller=True, aggregateMs=metrics, samplesMs=rows,
                  deliveryWarmupPerMode=3, gateWarmup=1, livePollSeconds=.15, distinctJobs=len(jobs))
    with args.output.open("x", encoding="utf8") as out:
        json.dump(result, out, indent=2)
        out.write("\n")


if __name__ == "__main__":
    main()
