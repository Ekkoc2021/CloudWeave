"""Local-only two API + distinct RUN worker verification. No process control, credentials or bodies in proof files."""
import argparse
from http.client import HTTPConnection
import json
from pathlib import Path
import sys
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from cluster_check import Checks
from evaluation_check import local_environment


def at(port, credentials):
    if not 0 < port <= 65535:
        raise ValueError("invalid loopback port")
    return Checks(lambda: HTTPConnection("127.0.0.1", port, timeout=40), credentials[0], credentials[2])


def publish(gateway):
    tag = uuid.uuid4().hex[:10]
    key = "relay-" + tag
    gateway.request("/admin/models/" + key, dict(expectedRevision=0, enabled=True, config=dict(
        name=key, kind="CHAT", model="fixture64", provider="local64",
        maxTokens=512, tools=True, streaming=True, thinking=True)), "PUT")
    dest = "/admin/agents/" + key
    policy = dict(mode="AUTO", reasoning="STREAM", steps="STREAM", answer="STREAM")
    spec = dict(name=key, description="", instructions="synthetic", mode="CHAT",
                historyTurns=0, timeoutSeconds=30, topK=3, tools=[], inputNames=[],
                modelRef=key + "@1", apiOutput=policy)
    gateway.request(dest, dict(expectedRevision=0, spec=spec), "PUT")
    gateway.request(dest + "/publish", dict(revision=1, expectedDeploymentVersion=0))
    return dict(key=key, idem=uuid.uuid4().hex)


def submit(gateway, state):
    return gateway.request("/v1/agents/" + state["key"] + "/invoke", dict(message="合成查单"),
                           **{"Idempotency-Key": state["idem"]})


def check(api, run, warm):
    url = "/v1/runs/" + run
    api.request(url + "/result", expected=(404,), other=True)
    result = api.request(url + "/result")
    events = api.request(url + "/events")
    assert api.request(url + "/events", **{"Last-Event-ID": "2"}) == events[2:]
    assert result["run"]["answer"] == "查单完成"
    assert result["reasoningIncomplete"] is not warm
    for group in (events, result["reasoning"]):
        pieces = [e for e in group if e["type"] == "reasoning.delta"]
        assert len(pieces) == 2
        if warm:
            assert "".join(e["text"] for e in pieces) == "token-Atoken-B"
        else:
            assert all("text" not in e for e in pieces)
    return len(events)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("state", type=Path, help="run locator only, never a credential")
    parser.add_argument("--warm", nargs="*", type=int, default=[])
    parser.add_argument("--cold", nargs="*", type=int, default=[])
    args = parser.parse_args()
    port, tokens = local_environment()
    if (not args.warm and not args.cold) or set(args.warm).intersection(args.cold):
        parser.error("pass distinct warm and/or cold API ports")
    edge = at(port, tokens)
    existing = args.state.exists()
    state = json.loads(args.state.read_text(encoding="utf8")) if existing else publish(edge)
    frames = submit(edge, state)
    run = frames[-1]["result"]["run"]["runId"]
    assert frames[-1]["type"] == "run.completed"
    assert any(e["type"] == "step.started" for e in frames)
    assert "".join(e["text"] for e in frames if e["type"] == "answer.delta") == "查单完成"
    if existing:
        assert run == state["run"]
    else:
        with args.state.open("x", encoding="utf8") as f:
            json.dump(dict(state, run=run), f)
    for warm, ports in [(True, args.warm), (False, args.cold)]:
        for peer in ports:
            count = check(at(peer, tokens), run, warm)
            print("PASS", peer, "live" if warm else "marker-only", count, "events, cursor, result, isolation")
    print("PASS", "same run" if existing else "created", "through gateway")


if __name__ == "__main__":
    main()
