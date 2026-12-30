"""Isolated two-node lab. Keep the established hybrid workload and probe P0 on each sample."""
import argparse
import hashlib
import json
import os
from http.client import HTTPConnection
from pathlib import Path
from time import perf_counter

import access_check as members
import intelligence_soak
from deployment_check import config, publish, save
from evaluation_check import Client, local_environment
from evaluation_live import make_suite, wait
from quality_access_check import subject
from resilience_check import model
from saturation_check import run
from smoke import BASE, TAG, request


def fixture_stats(protocol):
    # Fixed loopback destination, no service token, proxy or redirects.
    conn = HTTPConnection("127.0.0.1", 18194, timeout=6)
    try:
        conn.request("GET", "/quality-stats")
        response = conn.getresponse()
        assert response.status == 200
        data = json.loads(response.read(1024))
        assert data["protocol"] == "HTTP/" + protocol
        return dict(protocol=data["protocol"], requests=int(data.get("requests", 0)),
                    connections=int(data.get("connections", 0)))
    finally:
        conn.close()


def monitoring_probe():
    """Prepare one published control and a separate gated candidate. Monitor without model calls."""
    port, tokens = local_environment()
    client = Client(port, tokens[0])
    key = "sentinel-" + TAG
    path = "/admin/agents/" + key
    ref = model("ok")
    save(path, 0, config(ref))
    release = publish(path, 1, 0)["id"]
    name = "observer-" + TAG
    member = members.MEMBERS + "/" + name
    members.save(member, members.profile(members.scope([key])))
    reader = members.rotate(member)
    sample = dict(member=name, expectedMemberVersion=subject(name)["version"],
                  expectedRevision=2, message="synthetic", inputs={})
    save(path, 1, config(ref, "synthetic candidate"))
    suite = make_suite(client, [dict(id="probe", message="synthetic", expected=["OK"])])
    rule = path + "/regression"
    request(rule, dict(expectedRevision=0, enabled=True, suiteId=suite, maxAgeMinutes=150), "PUT")
    assert publish(path, 2, 1, 409)["code"] == "REGRESSION_PENDING"
    job = request(rule)["jobId"]
    assert wait(client, {"id": job})["report"]["passed"]

    def collect():
        start = perf_counter()
        state = request(rule)
        assert state["state"] == "PASSED" and state["jobId"] == job
        assert request(path + "/access-preview", sample)["verdict"] == "ALLOW"
        assert request("/v1/agents/" + key + "/contract", token=reader)["releaseId"] == release
        return dict(probeMs=round((perf_counter() - start) * 1000, 2), pinned=True)

    return collect


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--seconds", type=int, default=3600)
    parser.add_argument("--clients", type=int, default=12)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--fixture-protocol", choices=["1.0", "1.1"])
    args = parser.parse_args()
    local_environment()
    if (BASE != "http://127.0.0.1:8186" or os.getenv("CW_LOAD_PAIR") != "local"
            or args.seconds % 60 or args.output.exists() or args.jar.suffix != ".jar"):
        raise SystemExit("Use fresh isolated local replicas and full minutes")
    digest = hashlib.sha256(args.jar.read_bytes()).hexdigest()
    protocol = args.fixture_protocol
    if protocol:
        fixture_stats(protocol)
    collect = monitoring_probe()

    def sample():
        values = collect()
        if protocol:
            values["fixture"] = fixture_stats(protocol)
        return values

    try:
        run(args.seconds, args.clients, args.output, collect=sample, workload=intelligence_soak.configure)
    finally:
        # Keep identifying evidence even if the strict zero-failure assertion rejects the result.
        # Never turn an incomplete collection or failed request into a passing run.
        if args.output.is_file():
            data = json.loads(args.output.read_text("utf8"))
            assert hashlib.sha256(args.jar.read_bytes()).hexdigest() == digest
            data.update(synthetic=True, jarSha256=digest,
                        workload="hybrid skills + tools + scoped HTTP lookup + cross-node SSE + result",
                        sentinel="passed v2 job unchanged + member preview + published v1 contract")
            temp = args.output.with_suffix(".metadata.partial")
            temp.write_text(json.dumps(data, separators=(",", ":")) + "\n", encoding="utf8")
            temp.replace(args.output)


if __name__ == "__main__":
    main()
