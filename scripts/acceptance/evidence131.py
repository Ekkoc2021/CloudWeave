"""Check the saved two-round local observations and route changes. No new HTTP calls."""
from pathlib import Path
import json

from inventory_history import owners_before_domain_split
from route_coverage import inventory

ROOT = Path(__file__).resolve().parents[2]
RECORDS = ROOT / "docs/verification"


def check_round(results):
    expected = [
        ([58913, 58933], [58914, 58934], []),
        ([58913], [58914, 58934], [58923, 58933]),
        ([58913], [58914], [58923, 58933, 58924, 58934]),
    ]
    for i, (row, (runtime, model, closed)) in enumerate(zip(results["timeline"], expected, strict=True)):
        assert row["healthyTriple"] == {"runtime": runtime, "model": model}
        assert row["closedLocalPorts"] == closed
        if i:
            assert row["evaluationCases"] == 3 and row["chatFrames"] == 4
    replies = results["generateReplies"]
    assert set(replies) == {f"runtime -> {node} / model.generate" for node in ("model", "model-2")}
    assert min(replies.values()) > 0
    statuses = results["statuses"]
    assert sum(replies.values()) == sum(statuses["model.generate"].values())
    assert results["spans"] >= results["rpcCompletedIncludingBackground"] > sum(replies.values())
    assert results["dropped"] == 0
    for verb in ("GET", "PUT"):
        http = statuses[verb + " /admin/models/capacity/pool"]
        assert http["200"] > 0 and http["403"] > 0
        if verb == "PUT":
            assert http["409"] > 0


def check():
    if not __debug__:
        raise SystemExit("Enable assertions")
    data = json.loads((RECORDS / "131/functional.json").read_text(encoding="utf8"))
    current = dict(inventory())
    assert len(current) == data["ownership"]["httpRoutes"]
    ops = json.loads((RECORDS / "111/operations.json").read_text(encoding="utf8"))
    assert owners_before_domain_split(current) == {key: row["owner"] for key, row in ops.items()}
    for suite in data["build"].values():
        assert suite["executed"] + suite["skipped"] == suite["registered"]
        assert suite["executed"] > 0 and suite["failures"] == suite["errors"] == 0
    for name in ("diagnosticRound", "finalRebuild"):
        check_round(data[name])
    pool = "PUT /admin/models/capacity/pool"
    assert data["diagnosticRound"]["statuses"][pool]["503"] == 1
    final = data["finalRebuild"]["statuses"]
    assert set(final[pool]) == {"200", "403", "409"}
    assert final["model.generate"] == {"200": 15, "502": 2, "503": 6}
    assert final["model.settle"] == {"200": 23}
    common = data["checks"]["bothRounds"]
    assert common["tccPairedTerminal"] == ["RELEASED", "CANCELLED", "RELEASED"]
    assert common["standbyActiveWorkersAtDrain"] == 0
    print("Saved evidence consistent: two rounds, 9 -> 8 -> 7 JVMs. Final RPC replies include negative cases.")


if __name__ == "__main__":
    check()
