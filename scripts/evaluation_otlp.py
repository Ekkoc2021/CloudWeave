"""SDK-exported synthetic OTLP → local assessment → ordinary external replay. No network target."""
from evaluation_check import Client, local_environment
from evaluation_live import make_suite, wait
from evaluation_trials import study


def main():
    port, tokens = local_environment()
    admin = Client(port, tokens[0])
    config = next(m["example"] for m in admin.call("/studies/modules") if m["kind"] == "TELEMETRY")
    result = study(admin, "TELEMETRY", config)
    assert result["passed"]
    replay = result["detail"]["replay"]
    suite = make_suite(admin, [dict(id="case-1", message="Synthetic status",
                                    expected=["RESOLVED"], tools=["tool-1"])])
    replay.update(suiteId=suite, name="OTLP lab", priority=0)
    job = admin.submit(replay)
    detail = wait(admin, job)
    assert job["mode"] != "LIVE" and detail["report"]["passed"]
    Client(port, tokens[2]).call("/jobs/"+job["id"], expect=404)
    print("PASS", job["mode"], "self-reported, project isolated", result["metrics"])


if __name__ == "__main__":
    main()
