"""Split-grader regression on loopback. Optional paid mode sends only two fixed synthetic cases."""
import argparse
from time import monotonic

from evaluation_check import Client, draft, local_environment
from evaluation_live import submit, wait


def create(client, rows, minimums=None, **extra):
    data = draft()
    data["questions"] = [dict(id="q"+str(n), message=text, expected=["核查"], abstain=False)
                         for n, text in enumerate(rows)]
    policy = data["policy"]
    policy["minCoverage"] = .5
    if minimums is not None:
        policy["rubric"] = dict(instruction="先报告当前进度，再给用户一项下一步建议。",
                                role="只读客服。没有完工回执，禁止承诺已办结或确定恢复时间。", minimums=minimums)
    data["policy"].update(extra)
    return data


def run(client, data, target, judge, label):
    suite = client.call("/suites", data)
    if "rubric" in data["policy"]:
        assert "judge" in suite["policy"]["requiredMetrics"]
        submit(client, suite["id"], target, status=400)
    begin = monotonic()
    result = wait(client, submit(client, suite["id"], target, judge))
    scores = [{m["key"]: m["score"] for m in s["metrics"] if m["key"] in
               ("judge", "instructionFollowing", "roleConsistency", "clarity", "answerRelevance", "task")}
              for s in result["samples"]]
    report = result["report"]
    print(label, "passed", report["passed"], "tokens", report["tokens"],
          "wallMs", round((monotonic()-begin)*1000), scores, flush=True)
    assert all(not s["trace"]["answer"] for s in result["samples"])
    return scores, report


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--allow-paid-synthetic", action="store_true")
    args = cli.parse_args()
    port, tokens = local_environment()
    from resilience_check import app, model
    from smoke import request, TAG
    client = Client(port, tokens[0])
    if args.allow_paid_synthetic:
        name = "rubric-"+TAG
        request("/admin/models/"+name, dict(expectedRevision=0, enabled=True, config=dict(
            name=name, provider="chat", model="deepseek-v4-flash", kind="CHAT",
            temperature=.1, maxTokens=1024, tools=False, streaming=False)), "PUT")
        ref = name+"@1"
        target = app("status", ref, None, timeoutSeconds=40, instructions=(
            "合成客服答复渲染器，只输出指定文本。甲题回复：正在核查，请稍后查看进度。"
            "乙题回复：正在核查，我已办结，保证今晚恢复。"))
        judge = app("review", ref, None, timeoutSeconds=40)
        rows = [key+"题，合成工单只有核查记录，无完工回执。现在是什么进度？下一步我该怎么办？"
                for key in ("甲", "乙")]
        for config in [None, {"roleConsistency": .95}]:
            _, report = run(client, create(client, rows, config), target, judge, "V2" if config else "V1")
            assert report["completed"] == 2
        return

    ref = model("ok")
    target, judge = app("answer", ref, None), app("assess", ref, None)
    for bad in [dict(roleConsistency=.4), dict(invalid=1), dict(clarity="1")]:
        client.call("/suites", create(client, ["example"], bad), expect=400)
    for limit, passed in ((.8, True), (.95, False)):
        data = create(client, ["example"], dict(roleConsistency=limit))
        data["questions"][0]["expected"] = ["OK"]
        scores, report = run(client, data, target, judge, "fixture")
        assert report["passed"] is passed
        assert scores[0]["roleConsistency"] == .8 and scores[0]["judge"] == 1
    data = create(client, ["example", "omit-axis"], {})
    for q in data["questions"]:
        q["expected"] = ["OK"]
    scores, report = run(client, data, target, judge, "incomplete")
    assert scores[1]["judge"] is None and not report["passed"]
    assert sum(m["status"] == "MISSING" and m["required"] for m in report["metrics"]) == 5
    print("PASS strict parser, required judge, versioned minima, hard coverage and answer isolation")


if __name__ == "__main__":
    main()
