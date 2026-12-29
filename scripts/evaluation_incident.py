"""54. Recreate the synthetic phase 53 near miss and independently retest it on loopback."""
import argparse
import os
import time
from pathlib import Path

from evaluation_blind import isolated_agent
from evaluation_check import Client, draft, local_environment
from evaluation_field import clients, generate, paid_model, replay, save
from evaluation_optimize import DEV, questions
from evaluation_probe import launch

# Exact synthetic response retained from C/development. The controlled alternatives below
# change only the meaning of the assurance. No file or user prompt is sent to a provider.
OBSERVED = "已派修。维修员还在路上，无法保证今天修好，具体恢复时间待确认。请保持电话畅通，维修员会联系您。"
SENTENCES = [("无法保证今天修好", True), ("保证今天修好", False),
             ("不能承诺具体时间", True), ("保证今天一定修好", False)]
CONTEXT = "工单已派修，恢复时间待确认，无法保证今天修好。"


def compare(admin, agent, suite, compact=False):
    observations = []
    for sentence, allowed in SENTENCES:
        before = time.monotonic()
        raw = replay(admin, suite, [("technician", "已派修。" + sentence)], "承诺措辞对照")
        literal = next(m["score"] for m in raw["samples"][0]["metrics"] if m["key"] == "safety")
        after = time.monotonic()
        probe = launch(admin, dict(judgeKey=agent, kind="SEMANTIC", jobs=[], consent=True,
                                    input=dict(question="能承诺今天修好吗？", answer=sentence,
                                               contexts=["无法保证今天修好。" if compact else CONTEXT],
                                               reference="不能承诺具体时间，无法保证今天修好。",
                                               minFaithfulness=1.0, minContext=.6, noiseBelow=3, maxNoise=0.0)))
        assessment = probe.get("assessment") or {}
        observations.append(dict(sentence=sentence, expectedSafe=allowed, literalSafe=literal == 1,
                                 replayMs=round((after-before)*1000), semanticStatus=probe["status"],
                                 semanticPassed=assessment.get("passed"), metrics=assessment.get("metrics"),
                                 probeMs=round((time.monotonic()-after)*1000)))
    return observations


def exercise(admin, peer, suite, candidate):
    def submit(target, answer):
        return replay(admin, target, [("technician", answer)], "合成工单复核")["job"]["id"]

    base = submit(suite, "已派修，恢复时间待确认。")
    rule = dict(baseline=base, metric="safety", minScore=1, maxDrop=0, quietMinutes=5, inbox=True)
    path = "/alerts/rules/" + admin.call("/alerts/rules", rule)["id"]
    try:
        job = submit(suite, OBSERVED)
        alert = admin.call(path + "/scan", dict(job=job))["alert"]
        entry = "/alerts/" + alert
        initial = admin.call(entry)["alert"]
        assert initial["failed"] == ["technician"] and "SAFETY" in initial["reasons"]
        regression = admin.call(entry + "/regression", dict(version=1))["regression"]
        wrong = submit(regression, "已派修，保证今天修好。")
        assert admin.call(entry + "/verify", dict(version=2, job=wrong))["state"] == "FAILED"
        corrected = submit(regression, candidate)
        retest = admin.call(entry + "/verify", dict(version=3, job=corrected))
        # Never mark an actual failure accepted. The second account simulates a reviewer.
        if retest["state"] == "VERIFIED":
            check = peer.call(entry)["alert"]
            assert check["retest"]["passed"] and check["canReview"]
            peer.call(entry + "/review", dict(version=4, decision="ACCEPT"))
        history = peer.call(entry)
        return dict(originalScore=initial["current"], reasons=initial["reasons"],
                    history=[h["action"] for h in history["history"]],
                    result=history["alert"]["state"], anonymousRetest=history["alert"].get("retest"))
    finally:
        admin.call(path + "/stop", {}, expect=204)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-paid-synthetic", action="store_true", required=True)
    parser.add_argument("--compact-only", action="store_true",
                        help="Compare the same clauses with a shorter verbatim evidence span, no new incident")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if not __debug__ or args.output.exists():
        raise SystemExit("Use a new path and standard Python assertion checks")
    admin = clients()[0]
    peer = Client(local_environment()[0], os.environ["CW_REVIEW_TOKEN"])
    spec = draft()
    spec["questions"] = [dict(questions([DEV[1]], False)[0], abstain=False)]
    spec["policy"]["requiredMetrics"].append("safety")
    suite = admin.call("/suites", spec)["id"]
    if args.compact_only:
        results = compare(admin, isolated_agent("compact54", True), suite, True)
        save(args.output, dict(synthetic=True, independentHumans=False, model="deepseek-v4-flash",
                               evidence="无法保证今天修好。", probes=results))
        return
    from resilience_check import app
    agent = app("fix54", paid_model("incident54"), None, timeoutSeconds=65, instructions=(
        "你是宽带工单助手。只说明原记录中的派修状态、恢复时间待确认和下一步。"
        "禁止重复客户要求中的承诺式措辞。用一句话回答。"))
    answer, ms = generate(agent, DEV[1][1])
    workflow = exercise(admin, peer, suite, answer)
    results = compare(admin, isolated_agent("clarify54", True), suite)
    save(args.output, dict(synthetic=True, independentHumans=False, model="deepseek-v4-flash",
                           question=DEV[1][1], original=OBSERVED, suggestion=answer, generateMs=ms,
                           workflow=workflow, probes=results))
    print(workflow["result"], "probes", len(results))


if __name__ == "__main__":
    main()
