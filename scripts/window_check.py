"""Local only. Two replicas, disposable project, model_fixture. No external provider."""
from concurrent.futures import ThreadPoolExecutor
import time
import uuid

from governance_check import BASE, PORTS, request, submit, wait_result, app, model, VIEWER


def run():
    previous = request(BASE)
    original = previous["config"]
    revision = previous["revision"]
    target = app("window", model("ok"), None)
    audit = BASE+"/windows"
    request(audit, token=VIEWER, status=403)

    def publish(**changes):
        nonlocal revision
        value = request(BASE, dict(expectedRevision=revision, enabled=True,
                                    config={**original, **changes}), "PUT")
        revision = value["revision"]

    try:
        request(BASE, dict(expectedRevision=revision, enabled=True,
                           config=dict(original, windowMode="INVALID")), "PUT", status=400)
        for mode in ("DIRECT", "VERIFY", "SECOND"):
            publish(windowMode=mode, qps=1)
            report = request(audit)
            assert report["effective"] == mode and report["revision"] == revision
            assert not any(report["audit"][k] for k in ("requestDifferences", "tokenDifferences"))
            request(BASE, dict(expectedRevision=revision-1, enabled=True, config=original),
                    "PUT", status=409)
            time.sleep(1.2)
            idem = uuid.uuid4().hex
            with ThreadPoolExecutor(8) as pool:
                rows = list(pool.map(lambda i: submit(PORTS[i % 2], target, "same", idem), range(8)))
            assert all(code == 202 for code, _ in rows)
            ids = {row["runId"] for _, row in rows}
            assert len(ids) == 1 and submit(PORTS[1], target, "other", idem)[0] == 409
            assert wait_result(ids.pop())[0]["status"] == "completed"
            time.sleep(1.2)
            with ThreadPoolExecutor(8) as pool:
                race = list(pool.map(lambda i: submit(PORTS[i % 2], target, "qps"), range(8)))
            accepted = [body["runId"] for code, body in race if code == 202]
            assert len(accepted) == 1
            assert sum(code == 429 and body["code"] == "QPS_LIMIT" for code, body in race) == 7
            assert wait_result(accepted[0])[0]["status"] == "completed"
            publish(windowMode=mode, qps=1, rpm=1)
            time.sleep(1.2)
            assert submit(PORTS[0], target, "rpm")[1]["code"] == "RPM_LIMIT"
            print("PASS", mode, "8 retries return one run, 1/8 unique admitted, exact RPM, CAS and ACL")
    finally:
        request(BASE, dict(expectedRevision=revision, enabled=True, config=original), "PUT")
        assert request(BASE)["config"] == original


if __name__ == "__main__":
    run()
