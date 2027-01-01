"""Reconcile saved local observations. Does not call APIs or rerun any scenario."""
import json
from pathlib import Path
from inventory_history import owners_before_domain_split
from route_coverage import inventory

EVIDENCE = Path(__file__).resolve().parents[2] / "docs/verification/99"


def load(name):
    return json.loads((EVIDENCE / (name + ".json")).read_text(encoding="utf-8"))


def check():
    if not __debug__:
        raise SystemExit("Enable assertions")
    gateway = load("gateway")
    identity = load("identity")
    owners = owners_before_domain_split(dict(inventory()))
    assert not gateway["routingErrors"]
    rows = {item["route"]: item for item in gateway["routes"]}
    assert len(rows) == gateway["total"] == len(owners) == 218
    assert all(rows[key]["owner"] == domain for key, domain in owners.items())
    assert sum(gateway["statuses"].values()) == gateway["lines"]

    def ok(counts):
        return any(code.startswith("2") and count > 0 for code, count in counts.items())

    seen = {key for key, record in rows.items() if ok(record["responses"])}
    extra = {key for key, counts in identity["routes"].items() if ok(counts)}
    gap = set(owners) - seen
    assert gap == {"POST /identity/" + k for k in ("ldap", "admin/sync", "oidc/start", "oidc/callback")}
    assert gap <= extra and gateway["success"] == len(seen)
    assert len(gateway["serverErrors"]) == 26
    failures = {row["line"]: row for row in gateway["serverErrors"]}
    assert failures[11218]["status"] == "502" and failures[11716]["status"] == "503"
    assert all(row["expected"] == row["actual"] for row in failures.values())
    print(f"HTTP 2xx coverage: gateway {len(seen)}, isolated IAM adds {len(gap)}. Retained 26 HTTP 5xx.")

    for name in ("evaluation", "evaluation-replay"):
        result = load(name)
        assert result["passed"] and not result["missing"] and len(result["routes"]) == 39
        assert len(result["checks"]) == 23 and all(result["checks"].values())
        assert not any(code.startswith("5") for code in result["statuses"])
    extra_tests = load("supplement")
    assert {item["suite"] for item in extra_tests if item["exit"]} == {"acceptance/guard.py"}
    for test in load("platform")["checks"] + [{"script": "acceptance/guard.py", "rc": 1}]:
        if test["rc"]:
            assert any(item["suite"] == test["script"] and not item["exit"] for item in extra_tests)
    assert load("ticket")["scriptExitCode"] == 0
    assert len(load("ticket")["tickets"]) == 3
    assert all(not record["child_exit_code"] for record in load("recheck")["checks"].values())
    for name in ("rpc", "rpc-replay"):
        calls = load(name)["completedRpc"]
        for action in ("evaluation -> runtime / runtime.evaluate", "runtime -> studio / studio.version",
                       "runtime -> model / model.prepare", "studio -> evaluation / evaluation.prepare",
                       "runtime -> knowledge / knowledge.search", "runtime -> tool / tool.invoke",
                       "runtime -> iam / iam.resolve"):
            assert calls[action] > 0, action
        print(name, "completed responses", sum(calls.values()))
    first = load("rpc")["completedRpc"]
    counts = [first["runtime -> model / model." + a] for a in ("prepare", "ready", "release")]
    assert counts == [419, 417, 417]
    print("Saved observations consistent. See 99-acceptance.html for fault causes and limits.")


if __name__ == "__main__":
    check()
