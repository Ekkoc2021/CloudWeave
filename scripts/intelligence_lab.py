"""Optional additions to the isolated Studio fixtures. No network calls or real endpoints."""
import json
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
DEPLOY = SCRIPTS.parent / "deploy"


def configure(http_port=18196):
    if http_port not in (18196, 18197):
        raise ValueError("Use a local fixture")
    config = json.loads((DEPLOY / "test-resilience.json").read_text(encoding="utf8"))
    overlay = json.loads((DEPLOY / "test-studio.json").read_text(encoding="utf8"))["cw"]
    cw = config["cw"]
    cw["mcp"].update(overlay["mcp"])
    cw["enterprise"] = overlay["enterprise"]
    for op in cw["enterprise"]["http"]:
        op["origin"] = f"http://127.0.0.1:{http_port}"
    cw["enterprise"]["joints"].append(
        dict(project="line-a",tool="combo_lookup_bundle",paths={"region":"/filter/regions/*"}))
    # Metadata distractors for the large-candidate test. Never dispatch these synthetic aliases.
    cw["mcp"]["tools"] += [
        dict(project="line-a",name=f"other_{i}",description=f"计费记录查阅 {i}",
             endpoint="http://127.0.0.1:18193/mcp",parameter="workOrderId") for i in range(30)]
    cw.update({"operator-project":"line-a","queue-poll-ms":80,"workers":4})
    return config


if __name__ == "__main__":
    print(json.dumps(configure(),ensure_ascii=False))
