"""Grade real workflow views without collecting customer data or decision-maker identities."""
import copy
import time
import uuid

from evaluation_field import clients
from workflow_check import (ADMIN, ROOT, app, call, decision, job, manager, model, node,
                            publish, request, start, wait, workflow)


def route(key, outcome, steps):
    return dict(ref=key+"@1", outcome=outcome, path=[
        dict(id=k, kind=kind, agents=agents) for k, kind, agents in steps])


def assess(admin, rid, plan, expected=True):
    body = dict(kind="FLOW", jobs=[], input=dict(flowId=rid, plan=plan))
    a = admin.call("/studies", body)["assessment"]
    assert a["passed"] == expected, a["metrics"]
    return dict(passed=a["passed"], metrics=a["metrics"])


def checks(admin, other, a, b):
    key = publish("escalate", workflow(a, b))
    peer = manager()
    idem = uuid.uuid4().hex
    prompt = "合成专线故障，汇总线路和终端证据，等待主管批准"
    rid = start(key, prompt, idem=idem)["id"]
    assert start(key, prompt, idem=idem)["id"] == rid
    start(key, "不相同的升级请求", idem=idem, status=409)
    pending = wait(rid, "APPROVAL")
    assert pending["output"].index("LINE-101") < pending["output"].index("DEVICE-202")
    request(ROOT+rid, token=peer, status=404)
    decision(pending["execution"], "APPROVE", status=403)
    decision(pending["execution"], "APPROVE", "仅确认内部简报", peer)
    decision(pending["execution"], "APPROVE", "重复确认", peer, status=409)
    paused = wait(rid, "PAUSED")
    decision(paused["execution"], "RESUME", token=peer, status=404)
    decision(paused["execution"], "RESUME", token=ADMIN)
    view = wait(rid)
    assert view["output"] == "REVIEWED"
    first = {t["runId"] for t in pending["tasks"]}
    assert len(first) == 2 and first == {t["runId"] for t in view["tasks"] if t["node"] == "fan"}
    assert len(view["tasks"]) == 3 and sum(t["calls"] for t in view["tasks"]) == 3

    prefix = [("route", "ROUTE", []), ("fan", "PARALLEL", [a, b]), ("approval", "APPROVAL", [])]
    path = prefix+[("pause", "CHECKPOINT", []), ("summary", "AGENT", [a])]
    plan = route(key, "COMPLETED", path)
    actual = assess(admin, rid, plan)
    other.call("/studies", dict(kind="FLOW", jobs=[], input=dict(flowId=rid, plan=plan)), expect=404)
    swapped = copy.deepcopy(plan)
    swapped["path"][1]["agents"].reverse()
    wrong = assess(admin, rid, swapped, False)
    insufficient = assess(admin, rid, dict(plan, maxRetries=1, requireRecovery=True), False)
    denied = start(key, "合成专线故障，证据不足")["id"]
    rejection = wait(denied, "APPROVAL")
    decision(rejection["execution"], "REJECT", "资料不全，不得升级", peer)
    stopped = wait(denied, "REJECTED")
    assert stopped["output"] is None and len(stopped["tasks"]) == 2
    dismissed = assess(admin, denied, route(key, "REJECTED", prefix))
    generic = start(key, "家庭宽带账单咨询")["id"]
    assert len(wait(generic)["tasks"]) == 1
    simple = assess(admin, generic, route(key, "COMPLETED", [
        ("route", "ROUTE", []), ("generic", "AGENT", [b])]))
    return dict(completed=actual, rejected=dismissed, generic=simple,
                wrongSlot=wrong, timelineUnavailable=insufficient, stableTaskIds=len(first),
                replayIdempotent=True, changedBodyStatus=409, selfReviewStatus=403,
                staleApprovalStatus=409, otherProjectStatus=404, rejectedTasks=2, approvedTasks=3)


def benchmark(a, b, rounds=8):
    # Only compare gathering the same two markers. Reviewer wait is deliberately excluded.
    branches = dict(
        serial=[call("line", a, "WF13:A", "device"), call("device", b, "WF13:B")],
        parallel=[node("fan", "PARALLEL", jobs=[job(a, "WF13:A"), job(b, "WF13:B")], merge="LINES")])
    keys = {name: publish(name, nodes) for name, nodes in branches.items()}
    order = []
    samples = {name: [] for name in keys}
    for i in range(rounds+1):
        names = list(keys)
        if i % 2 == 0:
            names.reverse()
        if i:
            order.append(names)
        for name in names:
            t = time.perf_counter()
            view = wait(start(keys[name])["id"])
            elapsed = round(1000*(time.perf_counter()-t))
            assert view["output"] == "LINE-101\nDEVICE-202"
            assert len(view["tasks"]) == len({r["runId"] for r in view["tasks"]}) == 2
            if i:
                samples[name].append(elapsed)
    return dict(ms=samples, warmupPerArm=1, order=order, simulatedWorkMs=[850, 550])


def run():
    admin, _, other = clients()
    ref = model("ok")
    a, b = app("tele-line", ref, None), app("tele-device", ref, None)
    controls = checks(admin, other, a, b)
    print("PASS authorization, replay, FLOW evaluation and evidence limits", flush=True)
    return dict(synthetic=True, provider="fixture", controls=controls, gathering=benchmark(a, b))
