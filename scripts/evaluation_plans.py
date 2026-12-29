"""Disposable lab, plans-min-seconds=1 and tick <= 1s, ok fixture only. Never uses paid models."""
from concurrent.futures import ThreadPoolExecutor
import os
from time import monotonic, sleep
from evaluation_check import Client, local_environment
from evaluation_live import make_suite, submit, wait


def main():
    port, tokens = local_environment()
    from smoke import request
    from resilience_check import model, app
    admin, member, other = [Client(port, token) for token in tokens]
    review = Client(port, os.environ["CW_REVIEW_TOKEN"])
    member.call("/plans", expect=403)
    page = admin.call("/plans")
    assert page["enabled"] and page["minimum"] == 1
    ref = model("ok")
    key = app("watch", ref, None)
    suite = make_suite(admin, [dict(id="s", message="synthetic", expected=["OK"])])
    sample = wait(admin, submit(admin, suite, key))
    spent = sample["report"]["tokens"]
    assert spent > 0
    spec = dict(baseline=sample["job"]["id"], risk="HIGH", intervalSeconds=1,
                slots=3, samplePercent=100, tokenBudget=spent*4)
    for change in [dict(samplePercent=99), dict(slots=0), dict(intervalSeconds=0),
                   dict(tokenBudget=spent-1), dict(tokenBudget=str(spent))]:
        admin.call("/plans", dict(spec, **change), expect=400)
    other.call("/plans", spec, expect=404)

    def create(config):
        plan = admin.call("/plans", config)
        assert plan["state"] == "PENDING"
        return "/plans/"+plan["id"]

    def terminal(path, state, notice=None):
        start = monotonic()
        while monotonic()-start < 36:
            row = next(r for r in admin.call("/plans")["plans"] if path.endswith(r["id"]))
            if row["state"] not in ("PENDING", "ACTIVE"):
                print(row["state"], row["notice"], "slots", row["slot"], "batches", row["launched"],
                      "tokens", row["tokens"], "wallMs", round(1000*(monotonic()-start)))
                assert row["state"] == state and row["notice"] == notice
                return row
            sleep(.3)
        raise AssertionError("plan timeout")

    path = create(spec)
    admin.call("/plans", spec, expect=409)
    admin.call(path+"/approve", {}, expect=403)
    other.call(path+"/approve", {}, expect=404)
    assert admin.call(path+"/stop", {})["state"] == "STOPPED"
    review.call(path+"/approve", {}, expect=409)

    for rate in (100, 50, 25):
        path = create(dict(spec, slots=4, risk="STANDARD", samplePercent=rate))
        with ThreadPoolExecutor(2) as pool:
            replies = list(pool.map(lambda _: review.call(path+"/approve", {}, expect=(200, 409)), range(2)))
        assert sum(bool(r) for r in replies) == 1
        row = terminal(path, "DONE")
        assert row["launched"] == rate//25 and row["tokens"] == spent*row["launched"]
        assert admin.call("/jobs/"+row["lastJob"])["report"]["passed"]
        review.call("/jobs/"+row["lastJob"], expect=404)

    path = create(dict(spec, tokenBudget=spent))
    review.call(path+"/approve", {})
    assert terminal(path, "ALERT", "BUDGET_RESERVE")["launched"] == 1
    path = create(spec)
    updated = dict(name="v2", description="fixture", instructions="ok", historyTurns=0,
                   topK=3, mode="CHAT", modelRef=ref, timeoutSeconds=15)
    request("/admin/agents/"+key, dict(expectedRevision=1, spec=updated), "PUT")
    request("/admin/agents/"+key+"/publish", dict(revision=2))
    review.call(path+"/approve", {})
    assert terminal(path, "ALERT", "BLOCKED_409")["launched"] == 0
    assert not any(j["agentKey"] == key and j["releaseId"] != sample["job"]["releaseId"]
                   for j in admin.call("/jobs"))
    print("PASS two-person control, sampling, role, ownership, stop, race, reserve and version rollback")


if __name__ == "__main__":
    main()
