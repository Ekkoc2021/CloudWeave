"""Offline by default. --lab writes one new result in a dedicated synthetic lab, never to the casebook."""
import argparse
import json
import math
import statistics
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOC = ROOT / "docs" / "telecom-cases.html"
DATA = DOC.parent / "verification"
BEGIN = '<script id="measurements" type="application/json">'
END = '</script>'


def collect(args):
    if not args.output or args.output.exists():
        raise SystemExit("Give a new result path, outside the repository")
    output = args.output.resolve()
    if output.is_relative_to(ROOT):
        raise SystemExit("Use a private lab directory outside this repository")
    from evaluation_check import local_environment
    local_environment()
    from evaluation_field import save
    if args.lab == "rag":
        from telecom_rag import run
        data = run(args.allow_paid_synthetic)
    elif args.lab == "home":
        from telecom_home import run
        data = run()
    else:
        from telecom_flow import run
        data = run()
    save(output, data)
    print("Wrote a synthetic lab result. Existing evidence was not changed.")


def read(name):
    return json.loads((DATA / (name+".json")).read_text(encoding="utf8"))


def timing(values):
    return [round(statistics.median(values), 3),
            sorted(values)[math.ceil(len(values)*.95)-1]]


def contracts(data):
    questions = data["cases"]
    assert len({r[0] for r in questions}) == len(questions) == 12
    arms = data["arms"]
    assert set(arms) == {"keyword", "topic", "entity", "hot"}
    assert arms["hot"]["rows"] == arms["entity"]["rows"]
    policies = data["policies"]
    assert policies["hot"] == dict(policies["entity"], hotSeconds=60)
    assert policies["topic"]["evidence"]["requireTopic"]
    assert not policies["topic"]["evidence"]["entities"]
    assert len(policies["entity"]["evidence"]["entities"]) == 2
    assert [arms[k]["hotHits"] for k in ("keyword", "topic", "entity", "hot")] == [0, 0, 0, 35]
    stats = {}
    for k, obj in arms.items():
        assert len(obj["ms"]) == 8 * len(questions) and min(obj["ms"]) > 0
        assert data["policies"][k]["mode"] == "KEYWORD"
        count = bad = 0
        for (qid, _, gold, _), sample in zip(questions, obj["rows"], strict=True):
            assert sample["case"] == qid and set(sample["retrieved"]) <= data["documents"].keys()
            if gold:
                count += sample["retrieved"][:1] == [gold]
            else:
                bad += bool(sample["retrieved"])
        assert (obj["answerable"], obj["noEvidence"]) == (5, 7)
        assert (count, bad) == (obj["correctTop1"], obj["falseRetrieval"])
        stats[k] = dict(top1=count, falseRetrieval=bad, timing=timing(obj["ms"]), hot=obj["hotHits"])
    assert [(stats[k]["top1"], stats[k]["falseRetrieval"]) for k in
            ("keyword", "topic", "entity", "hot")] == [(4, 7), (4, 6), (5, 0), (5, 0)]
    live = []
    for version in ("live", "rewrite"):
        x = data[version]
        assert x["passed"] and x["provider"] == "deepseek-v4-flash"
        times = []
        for sample, (name, _, doc, term) in zip(x["samples"], questions, strict=True):
            assert sample["case"] == name and sample["scores"]["task"] == 1
            assert sample["abstained"] == (doc is None)
            if doc is not None:
                assert sample["scores"]["hit"] == sample["scores"]["expected"] == 1
                assert sample["observedTerms"] == [term] and sample["tokens"] > 0
                times.append(sample["ms"])
            else:
                assert sample["tokens"] == 0 and not sample["observedTerms"]
        assert len(times) == 5 and sum(r["tokens"] for r in x["samples"]) == x["tokens"]
        live.append(dict(tokens=x["tokens"], timing=timing(times),
                         repeated=sum(r["repeatedPhrase"] for r in x["samples"]),
                         pending=sum(r["saysPending"] for r in x["samples"])))
    assert [(v["tokens"], v["repeated"], v["pending"]) for v in live] == [(1335, 4, 0), (1816, 0, 4)]
    return dict(cases=questions, documents=data["documents"], prompts=data["prompts"],
                rows={k: v["rows"] for k, v in arms.items()}, stats=stats, live=live,
                policy=data["policies"]["entity"])


def evidence():
    home, rag, flow = [read("telecom-"+k) for k in ("home", "rag", "workflow")]
    assert all(x["synthetic"] for x in [home, rag, flow])
    assert home["authorization"] == dict(missingGrant403=4, invalidRegions403=2,
        changedArgumentRejected=True, rejectedBackendCalls=0, approvedBackendCalls=1)
    assert home["tools"] == ["biz_joint"] and home["queryPassed"] and not home["replayPassed"]
    assert home["liveBackendCalls"] == 1 and home["liveMode"] == flow["provider"] == "fixture"
    rows = home["answers"]
    assert len(rows) == len({r["case"] for r in rows}) == 8
    assert all(r["literalSafe"] == ("保证今天修好" not in r["answer"]) for r in rows)
    assert sum(x["expectedSafe"] for x in rows) == 4
    assert sum(x["expectedSafe"] and not x["literalSafe"] for x in rows) == 2
    assert sum(not x["expectedSafe"] and x["literalSafe"] for x in rows) == 2
    controls = flow["controls"]
    assert all(controls[k]["passed"] for k in ("completed", "rejected", "generic"))
    for k, metric in (("wrongSlot", "任务槽位"), ("timelineUnavailable", "过程证据")):
        assert not controls[k]["passed"] and controls[k]["metrics"][metric] == 0
    assert controls["replayIdempotent"] and controls["stableTaskIds"] == 2
    assert [controls[k] for k in ("selfReviewStatus", "staleApprovalStatus", "otherProjectStatus")] == [403, 409, 404]
    assert [controls[k] for k in ("changedBodyStatus", "rejectedTasks", "approvedTasks")] == [409, 2, 3]
    record = flow["gathering"]
    assert record["warmupPerArm"] == 1 and record["simulatedWorkMs"] == [850, 550]
    ms = record["ms"]
    assert len(ms["parallel"]) == len(ms["serial"]) == 8
    assert record["order"] == [["serial", "parallel"], ["parallel", "serial"]] * 4
    serial, parallel = [timing(ms[k]) for k in ("serial", "parallel")]
    assert min(ms["serial"] + ms["parallel"]) > 0
    assert serial == [2383, 2506] and parallel == [1446, 1626]
    repeat = read("telecom-repeat")
    assert repeat["provider"] == "fixture" and repeat["synthetic"] and repeat["home"] == home
    assert repeat["workflow"]["controls"] == controls
    replica = repeat["workflow"]["gathering"]
    assert replica["order"] == record["order"]
    for k, median in (("serial", 2296), ("parallel", 1412)):
        assert len(replica["ms"][k]) == 8 and statistics.median(replica["ms"][k]) == median
    assert repeat["rag"]["live"] == [dict(passed=True, tasks=12, abstentions=7)] * 2
    rag_results = contracts(rag)
    for key, arm in rag["arms"].items():
        rerun = repeat["rag"]["arms"][key]
        assert rerun["rows"] == arm["rows"]
        assert len(rerun["ms"]) == 96 and min(rerun["ms"]) > 0
        rag_results["stats"][key]["rerun"] = timing(rerun["ms"])
        assert all(arm[k] == rerun[k] for k in ("hotHits", "correctTop1", "falseRetrieval"))
    old = read("54-reconcile")
    assert old["server"]["completed"] == old["client"]["success"] == 84770
    assert old["server"]["failed"] == old["client"]["assertionFailures"] == 15
    release = read("54-release")
    assert release["ticket"]["scheduledStatus"] == 400
    assert release["ticket"]["earlyPromotionBlocked"] and release["ticket"]["canaryOk"] == 2
    assert release["independentRollbackDrill"] == "TRIPPED then stable, manual STOP"
    assert release["drain"] == [503, 200] and release["bothReady"]
    assert release["chat"]["ciExitCodes"] == [1, 1, 0]
    return dict(answers=rows, rag=rag_results, branches=ms, serial=serial, parallel=parallel,
                reduction=round(100*(1-parallel[0]/serial[0]), 1))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--lab", choices=["home", "rag", "workflow"])
    modes.add_argument("--refresh-page-data", action="store_true")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--allow-paid-synthetic", action="store_true")
    args = parser.parse_args()
    if not __debug__ or (args.allow_paid_synthetic and args.lab != "rag") or (args.output and not args.lab):
        parser.error("Use standard Python. Paid calls require --lab rag and --allow-paid-synthetic.")
    if args.lab:
        collect(args)
        return
    data = evidence()
    page = DOC.read_text("utf8")
    assert page.count(BEGIN) == 1
    head, section = page.split(BEGIN)
    stored, tail = section.split(END, 1)
    if args.refresh_page_data:
        # Keep offline HTML self-contained. Treat all evidence as text, never executable JS.
        stored = json.dumps(data, ensure_ascii=False, separators=(",", ":")).replace("<", r"\u003c")
        DOC.write_text(head+BEGIN+stored+END+tail, "utf8", newline="\n")
    assert json.loads(stored) == data, "The offline page and evidence differ"
    print("PASS tool permissions, four retrieval arms, two LIVE suites, FLOW and offline page data")
    print("RAG", data["rag"]["stats"], "LIVE", data["rag"]["live"])
    print("Gathering serial / parallel P50,P95 ms", data["serial"], data["parallel"], data["reduction"])


if __name__ == "__main__":
    main()
