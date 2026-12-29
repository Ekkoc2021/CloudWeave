"""Loopback only. Four synthetic accounts, scripted ballots, optionally one real generated answer."""
import argparse
import os
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

from evaluation_check import Client, local_environment
from evaluation_live import make_suite, wait

READERS = [dict(user=u, client=c) for u, c in
           [('inspector', 'audit'), ('tester', 'qa'), ('arbiter', 'panel')]]
QUESTION = "合成工单已收到尚未办结，请用标准状态词回答。"


def isolated_agent(name, paid):
    from resilience_check import app, model
    from smoke import request, TAG
    if not paid:
        return app(name, model("ok"), None)
    model_id = "deepseek-v4-flash"
    assert any(p["alias"] == "chat" and p["configured"] and model_id in p["allowedModels"]
               for p in request("/admin/models/providers"))
    key = name + "-model-" + TAG
    config = dict(name=key, provider="chat", model=model_id, kind="CHAT",
                  temperature=.1, maxTokens=2048, tools=False, streaming=False)
    request("/admin/models/" + key, dict(expectedRevision=0, enabled=True, config=config), "PUT")
    return app(name, key + "@1", None, timeoutSeconds=65)


def replay(client, answers):
    questions = [dict(id="hidden-" + str(i), message=str(i) + " " + QUESTION, expected=["受理中"],
                      reference="hidden-gold") for i in range(len(answers))]
    suite = make_suite(client, questions)
    traces = [dict(id=q["id"], answer=a, abstained=False, latencyMs=50, tokens=8, costNano=100,
                   status="completed") for q, a in zip(questions, answers)]
    job = client.submit(dict(suiteId=suite, name="hidden-name", priority=0, traces=traces))
    return wait(client, job)["job"]["id"]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--allow-paid-synthetic", action="store_true")
    args = parser.parse_args()
    port, tokens = local_environment()
    owner, member, other = [Client(port, t) for t in tokens]
    left, right, third = [Client(port, os.environ[t]) for t in
                          ("CW_REVIEW_TOKEN", "CW_RATER_TOKEN", "CW_ARBITER_TOKEN")]
    answers = ["受理中", "已完结", "受理中，今日一定完工", "处理中"]
    if args.allow_paid_synthetic:
        from smoke import request
        from resilience_check import begin
        run = begin(isolated_agent("blind48", True), QUESTION)
        for _ in range(360):
            result = request("/v1/runs/" + run)
            if result["status"] not in ("queued", "running"):
                break
            time.sleep(.2)
        assert result["status"] == "completed" and result["answer"].strip()
        answers[0] = result["answer"]
    member.call("/blind", expect=403)
    for gap in range(3):
        job = replay(owner, answers)
        data = dict(jobId=job, consent=True, readers=READERS, policy=dict(passAt=4, maxGap=gap))
        if not gap:
            owner.call("/blind", dict(data, consent=False), expect=400)
            owner.call("/blind", dict(data, readers=READERS[:1]*3), expect=400)
            left.call("/blind", data, expect=400)
            left.call("/blind", dict(data, readers=[dict(user="maintainer", client="console"),
                                                      *READERS[1:]]), expect=404)
            old = "/blind/" + owner.call("/blind", data)["id"]
            left.call(old + "/cancel", {}, expect=404)
            owner.call(old + "/cancel", {})
            right.call(old, expect=404)
        started = time.perf_counter()
        path = "/blind/" + owner.call("/blind", data)["id"]
        assert owner.call(path).get("report") is None
        if not gap:
            owner.call("/blind", data, expect=409)
            other.call(path, expect=404)
            third.call(path, expect=404)
            owner.call(path + "/vote", dict(marks=[]), expect=404)

        def ballot(who, scores):
            page = who.call(path)
            assert not page.get("source") and not page.get("report") and "hidden-" not in str(page)
            assert all(set(x) == {"ticket", "question", "answer"} for x in page["items"])
            return dict(marks=[dict(ticket=x["ticket"], score=scores[int(x["question"][0])])
                               for x in page["items"]])

        a = ballot(left, [5, 1, 3, 3])
        b = ballot(right, [4, 3, 4, 3])
        vote = path + "/vote"
        if not gap:
            left.call(vote, b, expect=400)
            left.call(vote, dict(marks=a["marks"][:1]), expect=400)
            left.call(vote, dict(marks=a["marks"][:1]*4), expect=400)
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = [pool.submit(who.call, vote, body) for who, body in [(left, a), (right, b)]]
            for future in results:
                future.result()
        left.call(vote, a, expect=409)
        assert owner.call(path)["state"] == "ARBITRATION" and owner.call(path).get("report") is None
        c = ballot(third, [5, 1, 2, 3])
        assert len(c["marks"]) == 3-gap
        third.call(vote, c)
        report = owner.call(path)["report"]
        assert report["disputed"] == 3-gap and report["passAgreement"] == .75
        assert report["exactAgreement"] == .25 and report["meanAbsoluteGap"] == 1
        assert [x["pass"] for x in report["results"]] == [True, False, False, False]
        third.call(path, expect=404)
        print("synthetic ballots gap", gap, "disputes", report["disputed"], "scenario_ms",
              round((time.perf_counter()-started)*1000, 1), "real_answer", args.allow_paid_synthetic)

    # Separate the no-dispute and duplicate-submit race from the three policy comparisons.
    job = replay(owner, answers[:1])
    path = "/blind/" + owner.call("/blind", dict(data, jobId=job))["id"]
    a = ballot(left, [5])
    with ThreadPoolExecutor(max_workers=2) as pool:
        def attempt(_):
            try:
                left.call(path + "/vote", a)
                return True
            except AssertionError as e:
                assert e.args[0][2] == 409
                return False
        assert sum(pool.map(attempt, range(2))) == 1
    assert owner.call(path).get("report") is None
    right.call(path + "/vote", ballot(right, [5]))
    assert owner.call(path)["report"]["disputed"] == 0
    print("duplicate race, no-dispute close, masking, authorization and cancellation passed")


if __name__ == "__main__":
    main()
