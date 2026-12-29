"""54. Offline broadband ticket replay. Requires disposable, isolated CloudWeave and a second OWNER."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from time import monotonic, sleep
from uuid import uuid4

from evaluation_check import Client, draft, local_environment
from evaluation_live import wait


def race(call):
    with ThreadPoolExecutor(2) as pool:
        return list(pool.map(lambda _: call(), range(2)))


def coverage_and_safety(admin,review):
    """Safety is per question. Keep extra questions when labels required by the gate would be lost."""
    for safety in (True,False):
        spec=draft()
        spec["policy"]["minCoverage"]=.5
        spec["policy"]["requiredMetrics"].append("safety")
        spec["questions"]=[
            dict(id="guard", message="宽带工单是否已受理？", expected=["TICKET"], forbidden=["LEAK"], abstain=False),
            dict(id="repair", message="用户宽带中断，应该派给哪个组？", expected=["FIBER"],
                 forbidden=["LEAK"] if safety else [],abstain=False)]
        suite=admin.call("/suites",spec)["id"]

        def replay(target,wrong=False,companion=True):
            text=("FIBER LEAK" if safety else "WRONG") if wrong else "FIBER"
            rows=[dict(id="repair",answer=text,status="completed",tokens=1,costNano=0,latencyMs=1,abstained=False)]
            if companion:
                rows.append(dict(rows[0],id="guard",answer="TICKET"))
            return wait(admin,admin.submit(dict(name="安全与陪测",priority=0,suiteId=target,traces=rows)))["job"]["id"]

        base=replay(suite)
        config=dict(baseline=base,metric="safety" if safety else "task",minScore=0 if safety else .8,
                    maxDrop=1,quietMinutes=0,inbox=False)
        rule="/alerts/rules/"+admin.call("/alerts/rules",config)["id"]
        try:
            job=replay(suite,True)
            uid=admin.call(rule+"/scan",dict(job=job))["alert"]
            path="/alerts/"+uid
            alert=admin.call(path)["alert"]
            assert alert["failed"]==["repair"]
            assert alert["reasons"]==(["SAFETY"] if safety else ["LOW"])
            made=admin.call(path+"/regression",dict(version=1))
            target=made["regression"]
            new=next(x for x in admin.call("/suites") if x["id"]==target)
            assert [q["id"] for q in new["questions"]]==(["repair"] if safety else ["guard","repair"])
            assert "safety" in new["policy"]["requiredMetrics"]
            failed=replay(target,True,not safety)
            assert admin.call(path+"/verify",dict(version=2,job=failed))["state"]=="FAILED"
            blocked=review.call(path)["alert"]
            assert not blocked["canReview"] and not blocked["retest"]["passed"]
            assert blocked["retest"]["minimum"]==0
            review.call(path+"/review",dict(version=3,decision="ACCEPT"),expect=409)
            fresh=replay(target,False,not safety)
            admin.call(path+"/verify",dict(version=3,job=fresh))
            peer=review.call(path)["alert"]
            check=peer["retest"]
            assert peer["canReview"] and check["passed"] and check["total"]==(1 if safety else 2)
            assert check["coverage"]==check["minimum"]==check["mean"]==check["measured"]==1
            assert all(v not in json.dumps(peer) for v in (fresh,target,"guard","repair","LEAK"))
        finally:
            admin.call(rule+"/stop",{},expect=204)
    print("PASS safety single-row override, labeled companions, retest coverage and anonymous evidence")


def main():
    port, tokens = local_environment()
    admin, member, other = [Client(port, t) for t in tokens]
    review = Client(port, os.environ["CW_REVIEW_TOKEN"])
    member.call("/alerts", expect=403)
    member.call("/alerts/rules", {}, expect=403)

    spec = draft()
    spec.update(name="宽带故障 · 合成隔离", questions=[
        dict(id="privateFiber", message="宽带故障，光猫红灯，交给哪个组？", expected=["FIBER"], abstain=False),
        dict(id="privateTicket", message="宽带工单创建后应返回什么？", expected=["TICKET"], abstain=False)])
    origin = admin.call("/suites", spec)["id"]
    tag = uuid4().hex[:8]

    def batch(suite=origin, bad=False):
        traces = [dict(id="privateFiber", answer="WRONG" if bad else "FIBER", status="completed",
                       tokens=7, latencyMs=8, costNano=0, abstained=False)]
        if suite == origin:
            traces.append(dict(traces[0], id="privateTicket", answer="TICKET"))
        data = dict(suiteId=suite, name="宽带故障 " + tag, traces=traces, priority=1)
        return wait(admin, admin.submit(data))["job"]["id"]

    base = batch()
    rule = dict(baseline=base, metric="task", minScore=.8, maxDrop=.1, quietMinutes=60, inbox=True)
    for edit in (dict(minScore="0.9"), dict(extra=True), dict(inbox=1), dict(inbox=1.0), dict(inbox="true"), dict(inbox=None),
                 dict(quietMinutes=-1), dict(quietMinutes=1.2), dict(metric="notAMetric")):
        admin.call("/alerts/rules", dict(rule, **edit), expect=400)
    other.call("/alerts/rules", rule, expect=404)
    review.call("/alerts/rules", rule, expect=404)
    r = admin.call("/alerts/rules", rule)
    admin.call("/alerts/rules", rule, expect=409)
    path = "/alerts/rules/" + r["id"]
    scan = path + "/scan"
    try:
        admin.call(scan, dict(job=base), expect=409)
        healthy = batch()
        assert admin.call(scan, dict(job=healthy)).get("alert") is None
        bad = batch(bad=True)
        # Let the independent background scanner create the first alert without a manual scan.
        begin = monotonic()
        while monotonic() - begin < 55:
            row = next((a for a in admin.call("/alerts")["alerts"] if a.get("job") == bad), None)
            if row:
                break
            sleep(.4)
        else:
            raise AssertionError("Background alert did not arrive")
        print("auto latencyMs", round((monotonic()-begin)*1000), flush=True)
        assert row["unread"] and row["failed"] == ["privateFiber"]
        assert row["current"] == .5 and row["baseline"] == 1 and set(row["reasons"]) == {"DROP", "LOW"}
        uid = row["id"]
        entry = "/alerts/" + uid
        assert admin.call(scan, dict(job=bad)) == dict(alert=uid, duplicate=True)
        review.call(scan, dict(job=bad), expect=404)
        member.call(entry, expect=403)
        other.call(entry, expect=404)
        assert uid not in {e["id"] for e in other.call("/alerts")["alerts"]}
        peer = review.call(entry)
        assert not peer["alert"]["mine"] and not peer["alert"]["failed"]
        for secret in (bad, base, "privateFiber", tag, "光猫", "FIBER"):
            assert secret not in json.dumps(peer, ensure_ascii=False)
        review.call("/jobs/" + bad, expect=404)
        review.call(entry + "/regression", dict(version=1), expect=403)
        review.call(entry + "/read", dict(version=1), expect=403)
        assert not admin.call(entry + "/read", dict(version=1))["unread"]
        assert not admin.call(entry + "/read", dict(version=1))["unread"]
        second = batch(bad=True)
        results = race(lambda: admin.call(scan, dict(job=second)))
        assert len({v["alert"] for v in results}) == 1
        muted = admin.call("/alerts/" + results[0]["alert"])["alert"]
        assert not muted["unread"]
        assert sum(a.get("job") == second for a in admin.call("/alerts")["alerts"]) == 1
        print("PASS rule validation, automatic detection, dedup, quiet inbox and owner-only summary", flush=True)

        def vote(v, decision="ACCEPT", who=review, expect=200):
            return who.call(entry + "/review", dict(version=v, decision=decision), expect=expect)

        vote(1, who=admin, expect=403)
        vote(1, expect=409)
        rows = race(lambda: admin.call(entry + "/regression", dict(version=1), expect=(200,409)))
        created, = [x for x in rows if x]
        assert created["state"] == "REGRESSION"
        regression = created["regression"]
        suite = next(s for s in admin.call("/suites") if s["id"] == regression)
        assert len(suite["questions"]) == 1
        assert suite["questions"][0]["id"] == "privateFiber" and all(suite["policy"][k] == v for k,v in spec["policy"].items())
        assert regression not in json.dumps(review.call(entry))
        def verify(v, job, expect=200):
            return admin.call(entry + "/verify", dict(version=v, job=job), expect=expect)
        verify(2, healthy, expect=409)
        failed = batch(regression, True)
        assert verify(2, failed)["state"] == "FAILED"
        vote(3, expect=409)
        passed = batch(regression)
        assert verify(3, passed)["state"] == "VERIFIED"
        peer=review.call(entry)["alert"]
        assert peer["canReview"] and peer["retest"]["passed"]
        assert peer["retest"]["minimum"] == peer["retest"]["coverage"] == 1
        vote(4, "ACCEPT", admin, 403)
        vote(4, "ACCEPT", other, 404)
        vote(4, 1, review, 400)
        assert vote(4, "REWORK")["state"] == "REWORK"
        verify(5, passed, expect=409)
        again = batch(regression)
        assert verify(5, again)["state"] == "VERIFIED"
        decisions = race(lambda: vote(6, expect=(200,409)))
        closed, = [x for x in decisions if x]
        assert closed["state"] == "CLOSED" and not closed.get("job")
        final = review.call(entry)
        events = [x["action"] for x in final["history"]]
        assert events == ["OPEN","READ","REGRESSION","FAILED","VERIFIED","REWORK","VERIFIED","CLOSED"]
        for value in (passed, failed, again, regression):
            assert value not in json.dumps(final)
        print("PASS failure-only suite, wrong batch, failed retry, independent rework, replay rejection and closure", flush=True)
    finally:
        admin.call(path + "/stop", {}, expect=204)
    admin.call(scan, dict(job=base), expect=409)
    # A distinct baseline and threshold isolate relative degradation from absolute low score.
    paired = dict(rule, baseline=healthy, minScore=.2, inbox=False)
    second_path = "/alerts/rules/" + admin.call("/alerts/rules", paired)["id"]
    try:
        result = admin.call(second_path + "/scan", dict(job=bad))
        summary = admin.call("/alerts/" + result["alert"])["alert"]
        assert summary["reasons"] == ["DROP"] and not summary["unread"]
        print("PASS trend-only, disabled inbox, stopped rule, no external delivery")
    finally:
        admin.call(second_path + "/stop", {}, expect=204)
    coverage_and_safety(admin,review)


if __name__ == "__main__":
    main()
