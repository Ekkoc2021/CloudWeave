"""Run only with test-resilience.json and the two loopback fixtures on disposable projects."""
from concurrent.futures import ThreadPoolExecutor
import json
import argparse
import os
from pathlib import Path
import math
import statistics
import time
import urllib.request
from access_check import ADMIN, MEMBERS, OTHER, TAG, VIEWER, finish, grant, profile, request, rotate, save, scope, start
from resilience_check import app, model

ROOT = "/admin/mcp"
REG = ROOT + "/registrations"
SKILLS = "/admin/skills"
DISCOVER = ROOT + "/servers/desk/tools"
INPUT = {"workOrderId": "WO-21"}


def fixture(mode=None):
    if mode:
        req = urllib.request.Request("http://127.0.0.1:18193/fixture", json.dumps(dict(mode=mode)).encode())
    else:
        req = "http://127.0.0.1:18193/stats"
    with urllib.request.urlopen(req, timeout=4) as res:
        return json.load(res)


def observed():
    with urllib.request.urlopen("http://127.0.0.1:18194/observations", timeout=4) as res:
        return json.load(res)["items"]


def proposal(name, **options):
    config = dict(server="desk", remote=name, purpose="查询模拟工单状态", exclusion="修改工单",
                  example="WO-21", maxChars=160, reconnect=True)
    return {**config, **options}


def review(alias, verdict, token=ADMIN, status=200):
    return request(REG+"/"+alias+"/decision", dict(status=verdict, reason="stage09 "+TAG),
                   token=token, status=status)


def version(key, config, expected=0, **kwargs):
    return request(SKILLS+"/"+key, dict(expectedRevision=expected, enabled=True, config=config), "PUT", **kwargs)


def skill(names, **options):
    config = dict(name="受控查询", summary="查询当前工单", instructions="SKILL_MARK 按工单号查询",
                  agents=[], tools=names, loading="INLINE", search=False)
    return {**config, **options}


def setup():
    fixture("normal")
    request(ROOT+"/servers", token=VIEWER, status=403)
    assert request(ROOT+"/servers", token=OTHER) == []
    request(DISCOVER, token=OTHER, status=404)
    first = request(DISCOVER+"?limit=1")
    assert first["total"] == 23 and len(first["items"]) == 1
    assert request(DISCOVER+"?limit=1&offset=1")["items"] != first["items"]
    assert request(DISCOVER+"?q=ticket")["items"][0]["remote"] == "lookup_ticket"
    request(DISCOVER+"?limit=51", status=400)
    fixture("cycle")
    request(DISCOVER, status=502)
    fixture("normal")
    actor = MEMBERS+"/maker-"+TAG
    save(actor, profile(scope(), "ADMIN"))
    manager = rotate(actor)
    candidates = request(DISCOVER+"?limit=50")["items"]
    used = {r["alias"] for r in request(REG)}
    available = [it["remote"] for it in candidates if "desk_"+it["remote"] not in used]
    assert len(available) >= 2, "Use a fresh lab database"
    remote, rejected = available[:2]
    alias = "desk_"+remote
    request(REG, proposal("write_ticket"), token=manager, status=404)
    request(REG, proposal(remote, exclusion=""), token=manager, status=400)
    request(REG, proposal(remote, endpoint="http://invalid"), token=manager, status=400)
    request(REG, proposal(rejected))
    review("desk_"+rejected, "APPROVED", status=403)
    review("desk_"+rejected, "REJECTED")
    assert request(REG, proposal(remote), token=manager)["status"] == "PENDING"
    assert alias not in request("/admin/tools")
    request(REG, proposal(remote), token=manager, status=409)
    review(alias, "APPROVED", token=manager, status=403)
    review(alias, "APPROVED", token=OTHER, status=404)
    fixture("drift")
    review(alias, "APPROVED", status=409)
    fixture("normal")

    def approve(_):
        try:
            review(alias, "APPROVED")
            return True
        except AssertionError as err:
            assert err.args[0][1] == 409
            return False
    with ThreadPoolExecutor(2) as pool:
        assert sum(pool.map(approve, range(2))) == 1
    assert alias in request("/admin/tools") and alias not in request("/admin/tools", token=OTHER)
    assert alias in json.dumps(request(ROOT+"/reviews"))
    assert "endpoint" not in json.dumps(request(REG)) and "bearer" not in json.dumps(request(REG))
    print("PASS paged discovery, cycle/unsafe denied, isolated review, contract drift, single winning approval", alias)
    return alias


def turn(token, agent, expected="completed", message="MCP09"):
    return finish(token, start(token, agent, message, inputs=INPUT), expected)


def compare(groups, output):
    if os.environ.get("CW_FUNCTIONAL_ONLY") == "1":
        for name, agent in groups.items():
            fixture("normal")
            turn(ADMIN, agent)
            assert fixture()["calls"] == 1
            print("PASS single authorized MCP call", name)
        return
    samples = {name: [] for name in groups}
    first = {}
    for i in range(9):
        names = list(groups)
        for name in names[i % len(names):]+names[:i % len(names)]:
            fixture("normal")
            start_at = time.perf_counter()
            turn(ADMIN, groups[name])
            duration = (time.perf_counter()-start_at)*1000
            trace = observed()
            assert fixture()["calls"] == 1
            expected = 4 if name == "deferred" else 2
            first[name] = trace[-expected]["schemaBytes"]
            if i:
                samples[name].append(duration)
    if output:
        output.write_text(json.dumps({name:dict(firstSchemaBytes=first[name],
            ms=[round(n, 2) for n in data]) for name, data in samples.items()}, indent=2)+"\n", encoding="utf-8")
    for name, data in samples.items():
        print("BENCH", name, "firstSchemaBytes", first[name], "n", len(data),
              "p50 %.1f p95 %.1f" % (statistics.median(data), sorted(data)[math.ceil(.95*len(data))-1]),
              "ms", [round(v, 1) for v in data])


def test(output):
    alias = setup()
    ref = model("no-tool", tools=True)
    key = "skill-"+TAG
    bound = "deferred-"+TAG
    cfg = skill([alias], agents=[bound], loading="ON_DEMAND", search=True)
    version(key, cfg, token=VIEWER, status=403)
    version(key, skill(["no_such_tool"]), status=400)
    version(key, cfg)
    version(key, cfg, status=409)
    package = request(SKILLS+"/"+key+"@1/export")
    request(SKILLS+"/"+key+"@1/export", token=OTHER, status=404)
    assert request(SKILLS+"/import", package) == cfg
    request(SKILLS+"/import", {**package, "format": "unknown"}, status=400)
    request(SKILLS+"/import", {**package, "command": "ignored"}, status=400)
    config = dict(mode="AGENT", tools=[alias, "current_date"], inputNames=["workOrderId"],
                  requiredTools=[alias], skillRef=key+"@1")
    app("outside", ref, None, expected=403, **config)
    request("/admin/agents/"+bound, dict(expectedRevision=0, spec=dict(
        name="invalid", mode="AGENT", description="", instructions="test", tools=[alias], skill="inline",
        skillRef=key+"@1", topK=3, historyTurns=0, timeoutSeconds=10)), "PUT", status=400)
    app("deferred", ref, None, **config)
    version(key, {**cfg, "instructions": "VERSION_TWO"}, 1)
    version("inline-"+TAG, skill([alias]))
    direct = app("direct", ref, None, **{**config, "skillRef": "inline-"+TAG+"@1"})
    legacy = app("legacy", ref, None, mode="AGENT", tools=["lookup_ticket"], requiredTools=["lookup_ticket"],
                 inputNames=["workOrderId"])
    print("PASS skill import preview, project and application scope, pinned revisions, inline conflict")
    actor = MEMBERS+"/agent-"+TAG
    rights = scope([bound], objects=[alias+"/WO-21"])
    save(actor, profile(rights, delegable=True))
    employee = rotate(actor)
    start(employee, bound, status=403, inputs={"workOrderId": "WO-22"})
    child = grant(employee, scope([bound]))["token"]
    start(child, bound, status=403, inputs=INPUT)
    delegated = grant(employee, rights)["token"]
    fixture("normal")
    old = turn(delegated, bound)
    trace = observed()[-4:]
    assert [r["tools"] for r in trace] == [["load_skill"], ["search_tools"], [alias], []], trace
    assert not trace[0]["hasBody"] and trace[1]["hasBody"]
    assert fixture()["calls"] == 1
    guessed = turn(employee, bound, "failed", "MCP09_GUESS")
    assert guessed["error"]["code"] == "ACCESS_DENIED" and fixture()["calls"] == 1
    print("PASS employee/delegated object ACL, model saw only load -> search -> approved alias -> none")
    for failure, code, calls in (("drift", "CONFLICT", 0), ("oversize", "TOOL_OUTPUT", 1),
                                 ("drop-call", "MCP_UNAVAILABLE", 1)):
        fixture(failure)
        result = turn(ADMIN, direct, "failed")
        assert result["error"]["code"] == code and fixture()["calls"] == calls, (failure, result["error"], fixture())
    fixture("disconnect")
    turn(ADMIN, direct)
    assert fixture()["starts"] == 2 and fixture()["calls"] == 1, fixture()
    print("PASS live drift blocked, oversized output rejected, discovery reconnect, no call replay")
    compare(dict(static=legacy, dynamic=direct, deferred=bound), output)
    request(SKILLS+"/"+key+"/retire", dict(expectedRevision=1), status=409)
    request(SKILLS+"/"+key+"/retire", dict(expectedRevision=2))
    version(key, cfg, 3, status=409)
    request("/v1/runs/"+old["runId"], token=delegated, status=409)
    start(delegated, bound, status=409, inputs=INPUT)
    assert not request("/v1/agents", token=delegated)["items"]
    assert not request("/v1/agents", token=employee)["items"]
    fixture("slow")
    start(ADMIN, direct, "MCP09", inputs=INPUT)
    deadline = time.time()+8
    while fixture()["lists"] == 0 and time.time() < deadline:
        time.sleep(.05)
    assert fixture()["lists"] == 1
    review(alias, "REVOKED")
    time.sleep(1.8)
    assert fixture()["calls"] == 0 and fixture()["lists"] >= 2, fixture()
    assert alias not in request("/admin/tools")
    start(ADMIN, direct, status=403, inputs=INPUT)
    fixture("normal")
    request(REG, proposal(alias[5:]), status=409)
    print("PASS skill tombstone, old history denied, MCP revoked during discovery before dispatch")


if __name__ == "__main__":
    try:
        parser = argparse.ArgumentParser()
        parser.add_argument("--samples", type=Path, help="Optional output for raw comparison samples")
        test(parser.parse_args().samples)
    finally:
        fixture("normal")
