"""Opt-in gate acceptance. Fixed synthetic prompts only. Uses real quota, never reads a dataset."""
import argparse
import json
import time
import uuid
from pathlib import Path

from deployment_check import config, publish, save
from evaluation_check import Client, draft, local_environment
from evaluation_real import SHORT, questions
from smoke import TAG, request


def observe(client, job_id, start):
    while time.monotonic() - start < 260:
        data = client.call("/jobs/" + job_id)
        state = data["job"]["status"]
        if state == "COMPLETED":
            report = data["report"]
            assert data["job"]["mode"] == "LIVE" and report["tokens"] > 0
            summary = {key: report[key] for key in ("passed", "completed", "tokens", "p50Ms", "p95Ms")}
            summary["elapsedMs"] = round(1000 * (time.monotonic() - start))
            summary["samples"] = [
                {key: row["trace"][key] for key in ("id", "tokens", "status", "latencyMs")}
                for row in data["samples"]]
            return data["job"]["releaseId"], summary
        assert state in ("QUEUED", "RUNNING"), state
        time.sleep(.6)
    raise TimeoutError("Inspect existing evaluation. Do not resubmit blindly.")


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("--allow-paid-synthetic", action="store_true", required=True)
    cli.add_argument("output", type=Path)
    args = cli.parse_args()
    port, keys = local_environment()
    client = Client(port, keys[0])
    model = "deepseek-v4-flash"
    assert any(p["alias"] == "chat" and p["configured"] and model in p["allowedModels"]
               for p in request("/admin/models/providers"))
    key = "quality-live-" + TAG
    path = "/admin/agents/" + key
    gate = path + "/regression"
    api = "/v1/agents/" + key
    records = dict(model=model, synthetic=True, temperature=0.1, maxTokens=1024, batches=[])
    with args.output.open("x", encoding="utf8") as out:
        request("/admin/models/" + key, dict(expectedRevision=0, enabled=True, config=dict(
            name=key, provider="chat", model=model, kind="CHAT", temperature=.1, maxTokens=1024,
            tools=False, streaming=False)), "PUT")
        spec = dict(config(key + "@1", SHORT), timeoutSeconds=65)
        for version in (1, 2):
            prev = version - 1
            save(path, prev, dict(spec, description="synthetic " + str(version)))
            data = draft()
            data["questions"] = [dict(q, abstain=False) for q in questions()]
            data["policy"].update(minScore=1, maxP95Ms=60000)
            if version == 2:
                # Negative control with a deliberately impossible rubric, not a statement about model quality.
                data["questions"] = [dict(data["questions"][0], expected=["UNAVAILABLE_SYNTHETIC_66"])]
            suite = client.call("/suites", data)
            request(gate, dict(enabled=True, expectedRevision=prev, suiteId=suite["id"], maxAgeMinutes=30), "PUT")
            start = time.monotonic()
            assert publish(path, version, prev, 409)["code"] == "REGRESSION_PENDING"
            candidate, report = observe(client, request(gate)["jobId"], start)
            records["batches"].append(report)
            print(version, report["completed"], report["tokens"], report["passed"], flush=True)
            if version == 1:
                assert report["passed"] and request(gate)["state"] == "PASSED"
                request(api + "/contract", status=404)
                live = publish(path, version, prev)["id"]
                assert live == candidate
                result = request(api + "/invoke?stream=false", dict(message=questions()[0]["message"]),
                                 **{"Idempotency-Key": uuid.uuid4().hex})
                assert result["run"]["answer"].strip() == "QH73"
                records["verifiedJson"] = True
            else:
                assert not report["passed"] and request(gate)["state"] == "FAILED"
                assert publish(path, version, prev, 409)["code"] == "REGRESSION_FAILED"
                assert candidate != live == request(api + "/contract")["releaseId"]
                records["negativeBlocked"] = True
        json.dump(records, out, indent=2)
        out.write("\n")


if __name__ == "__main__":
    main()
