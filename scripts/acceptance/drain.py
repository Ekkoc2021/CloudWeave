"""Maintenance drill against two *disposable* direct API ports, configured operator project only."""
import argparse
import json
import uuid
from http.client import HTTPConnection

from replicas import at, local_environment, publish, submit


def health(port, path, expected):
    conn = HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        conn.request("GET", "/actuator/health/" + path)
        response = conn.getresponse()
        assert response.status == expected, (path, response.status)
        response.read()
    finally:
        conn.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("primary", type=int)
    parser.add_argument("standby", type=int)
    args = parser.parse_args()
    port, tokens = local_environment()
    assert len({port, args.primary, args.standby}) == 3
    gateway = at(port, tokens)
    first = at(args.primary, tokens)
    other = at(args.standby, tokens)
    control = "/admin/instance"
    first.request("/admin/agents", expected=(404,))
    first.request(control, other=True, expected=(403,))
    assert first.request(control + "/runtime")["dbTimeouts"] >= 0
    a = first.request(control)
    b = other.request(control)
    assert a["instance"] != b["instance"] and not a["draining"] and not b["draining"]
    state = publish(gateway)
    old = submit(first, state)[-1]["runId"]
    first.request(control, dict(instance=b["instance"], draining=True), "PUT", expected=(409,))
    try:
        first.request(control, dict(instance=a["instance"], draining=True), "PUT")
        health(args.primary, "readiness", 503)
        health(args.primary, "liveness", 200)
        health(args.standby, "readiness", 200)
        for suffix in ["runs", "invoke"]:
            path = "/v1/agents/" + state["key"] + "/" + suffix
            conn = HTTPConnection("127.0.0.1", args.primary, timeout=5)
            try:
                headers = {"Idempotency-Key": uuid.uuid4().hex, "Authorization": "Bearer " + tokens[0],
                           "Content-Type": "application/json"}
                conn.request("POST", path, b'{"message":"synthetic"}', headers)
                res = conn.getresponse()
                assert res.status == 503 and res.getheader("Retry-After") == "3"
                assert json.loads(res.read())["code"] == "DRAINING"
            finally:
                conn.close()
        assert first.request("/v1/runs/" + old + "/result")["run"]["status"] == "completed"
        state["idem"] = uuid.uuid4().hex
        accepted = submit(other, state)[-1]
        assert accepted["type"] == "run.completed" and accepted["runId"] != old
    finally:
        first.request(control, dict(instance=a["instance"], draining=False), "PUT")
    health(args.primary, "readiness", 200)
    assert submit(first, state)[-1]["runId"] == accepted["runId"]
    print("PASS direct operator ACL, instance fence, readiness, runs + invoke, result, peer and replay")


if __name__ == "__main__":
    main()
