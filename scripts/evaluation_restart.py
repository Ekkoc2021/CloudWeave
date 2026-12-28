"""Two independent steps for an isolated loopback restart drill. No process or DB control."""
import argparse
import time
import uuid

from evaluation_check import Client, local_environment, draft


def begin(client):
    from resilience_check import app, model
    from evaluation_live import make_suite, submit
    target = app("resume", model("ok"), None, timeoutSeconds=90)
    questions = [dict(id="q"+str(n), message="resume "+str(n), expected=["OK"]) for n in range(20)]
    job = submit(client, make_suite(client, questions), target)
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        detail = client.call("/jobs/" + job["id"])
        if detail["job"]["done"] >= 2:
            assert detail["job"]["status"] == "RUNNING"
            print(job["id"], detail["samples"][0]["trace"]["runId"], detail["job"]["done"])
            return
        time.sleep(.1)
    raise AssertionError("batch did not advance")


def verify(client, job_id, first_run):
    from evaluation_live import wait
    result = wait(client, {"id": str(uuid.UUID(job_id))})
    traces = [row["trace"] for row in result["samples"]]
    assert traces[0]["runId"] == str(uuid.UUID(first_run))
    assert [r["id"] for r in traces] == ["q"+str(n) for n in range(20)]
    assert len({r["runId"] for r in traces}) == 20
    assert all(t["tokens"] == 6 for t in traces)
    assert result["report"]["passed"] and result["report"]["tokens"] == 120
    print("PASS 20/20, first run preserved, distinct runs, 120 tokens")


def boundary(client):
    # Maximum number of questions. Includes a partial last database batch.
    suite = draft()
    suite["questions"] = [dict(id=f"q{n}", abstain=False, message="test", expected=["OK"])
                          for n in range(100)]
    target = client.call("/suites", suite)
    data = dict(suiteId=target["id"], name="batch boundary", priority=2,
                traces=[dict(id=q["id"], status="completed", answer="OK", tokens=2, costNano=1,
                             latencyMs=4, abstained=False) for q in reversed(suite["questions"])])
    t0 = time.monotonic()
    accepted = client.submit(data)
    from evaluation_live import wait
    out = wait(client, accepted)
    assert [s["trace"]["id"] for s in out["samples"]] == [q["id"] for q in suite["questions"]]
    assert out["report"]["tokens"] == 200 and out["report"]["passed"]
    print("PASS 100 samples, reversed input, 200 tokens, elapsed ms", round((time.monotonic()-t0)*1000))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["begin", "verify", "boundary"])
    parser.add_argument("ids", nargs="*")
    args = parser.parse_args()
    port, keys = local_environment()
    {"begin": begin, "verify": verify, "boundary": boundary}[args.action](Client(port, keys[0]), *args.ids)
