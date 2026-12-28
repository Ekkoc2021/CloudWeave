"""35–36. Isolated HTTP tests of structured observations and read-only paired decisions."""
from copy import deepcopy
import json
from pathlib import Path
import uuid

from evaluation_check import Client, draft, local_environment
from evaluation_live import wait

METRICS = ["memoryAccuracy", "memoryRelevance", "memoryRecency", "memoryConflict",
           "memoryConsistency", "mcpSelection", "mcpArguments", "mcpRecovery",
           "mcpProtocol", "mcpSequence"]


def probes(client, member, other, a, b, foreign):
    query = dict(jobs=[b, a], metric="memoryRecency", minScore=.9, maxDrop=.05, graph=dict(
        root="ok", nodes=[
            dict(id="ok", op="ALL", inputs=["action", "time"]),
            dict(id="action", op="SCORE", metric="mcpArguments", threshold=1),
            dict(id="time", op="SCORE", metric="memoryRecency", threshold=1)]))
    points = client.call("/insights", query)
    assert points["advisoryOnly"]
    prev, current = points["points"]
    assert prev["job"] == a and prev["decision"]["state"] == "PASS"
    assert current["job"] == b and current["decision"]["state"] == "FAIL" and current["alerts"]
    assert abs(current["score"] - 2/3) < 1e-8

    missing = deepcopy(query)
    missing["graph"]["nodes"][0]["op"] = "ANY"
    missing["graph"]["nodes"][1]["metric"] = "judge"
    assert client.call("/insights", missing)["points"][0]["decision"]["state"] == "MISSING"
    bad = deepcopy(query)
    bad["graph"]["nodes"][0]["inputs"][0] = "ok"
    client.call("/insights", bad, expect=400)
    client.call("/insights", dict(query, jobs=[a, foreign]), expect=409)
    client.call("/insights", dict(query, jobs=[a, a]), expect=400)
    client.call("/insights", dict(query, metric="unknown"), expect=400)
    member.call("/insights", query, expect=403)
    other.call("/insights", query, expect=404)
    assert not client.call("/jobs/" + b)["reviews"]
    print("PASS trends, paired regression, graph FAIL/PASS/MISSING, cycle, wrong source, roles")


def main():
    port, tokens = local_environment()
    client, member, other = [Client(port, t) for t in tokens]
    fixture = Path(__file__).resolve().parents[1] / "docs/verification/35-example.json"
    case = json.loads(fixture.read_text(encoding="utf8"))
    spec = draft()
    spec["questions"] = case["questions"]
    spec["policy"]["requiredMetrics"].extend(METRICS)
    suite = client.call("/suites", spec)
    body = dict(suiteId=suite["id"], priority=2, name="memory mcp", traces=case["traces"])
    client.call("/jobs", dict(suiteId=suite["id"], name="bad", priority=0, agentKey="assistant"),
                key=uuid.uuid4().hex, expect=400)
    wrong = deepcopy(body)
    del wrong["traces"][0]["observations"]
    client.submit(wrong, expect=400)
    external = dict(alias="desk", revision="fixture-35", adapter="HTTP_JSON", costKnown=True, tokensKnown=True)
    client.submit(dict(body, external=dict(external, adapter="OPENAI_CHAT")), expect=400)
    good = wait(client, client.submit(body))
    assert good["report"]["passed"]
    values = {m["key"]: m["score"] for m in good["samples"][0]["metrics"]}
    assert all(values[m] == 1 for m in METRICS)
    source = wait(client, client.submit(dict(body, external=external)))
    invalid = deepcopy(body)
    observed = invalid["traces"][0]["observations"]
    observed["memory"][2]["used"] = observed["memory"][0]["used"]
    observed["mcp"][1]["args"]["ticket"] = "integer:v_case"
    broken = wait(client, client.submit(invalid))
    scores = {m["key"]: m["score"] for m in broken["samples"][0]["metrics"]}
    assert not broken["report"]["passed"] and scores["mcpArguments"] == .5
    assert scores["memoryConsistency"] == 0
    print("PASS ten structured metrics, stale use, argument mismatch, missing and forged evidence")
    probes(client, member, other, good["job"]["id"], broken["job"]["id"], source["job"]["id"])


if __name__ == "__main__":
    main()
