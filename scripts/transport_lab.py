"""Run one synthetic phase 19 capture against pre-provisioned, isolated cw19 Docker replicas.

Use a Docker context for the lab host, localhost forwards on 18187/18188 and environment-only
credentials. This driver never provisions containers other than the transient client. Review the
runbook before enabling it. For analysis without Docker, use transport_report.py.
"""
import argparse
from functools import cache
import json
import os
from pathlib import Path
import subprocess
import time

import pressure_check
from resilience_check import app, model
from smoke import ADMIN, BASE, request
from transport_probe import probe
from transport_report import NAMES

QUOTA = "/admin/governance"


def docker(*args, payload=None):
    result = subprocess.run(["docker", *args], input=payload, stdout=subprocess.PIPE,
                            timeout=180, check=True)
    return result.stdout.decode("utf8")


def counters():
    result = {}
    for name in ("a", "b", "pg"):
        text = docker("exec", "cw19-"+name, "cat", "/sys/fs/cgroup/cpu.stat")
        result[name] = {k: int(v) for k, v in (line.split() for line in text.splitlines())}
    return result


def bridge(key, mode, n):
    script = Path(__file__).with_name("transport_probe.py").read_text("utf8")
    args = dict(lab="isolated", key=key, token=ADMIN, path="bridge", mode=mode, count=n)
    image = os.environ["CW_LAB_PYTHON"]
    if image.startswith("-"):
        raise ValueError("invalid image")
    raw = docker("run", "-i", "--rm", "--pull=never", "--network", "cw19-test",
                 "--memory", "100m", "--cpus", "0.70", "--pids-limit", "64", "--read-only",
                 "--security-opt", "no-new-privileges", "--cap-drop", "ALL", "--user", "65532:65532",
                 image, "python", "-IB", "-c", script, payload=json.dumps(args).encode())
    return json.loads(raw)


def workload():
    for mode, n in [("keep8", 512), ("short12", 384), ("bound16", 512), ("keep8", 384)]:
        yield "bridge", mode, n, "warm"
    for path, main, short, rounds, n in [("bridge", "keep8", "short12", 5, 320),
                                          ("forward", "keep8", "short16", 3, 192)]:
        for i in range(rounds):
            for mode in ([main, short] if i % 2 == 0 else [short, main]):
                yield path, mode, n, "round"+str(i)
            if path == "bridge" and i % 2 == 0:
                yield path, "bound16", n, "round"+str(i)


def capture(path, paced):
    if path.exists():
        raise FileExistsError(path)
    before = request(QUOTA)
    if not before["enabled"] or before["config"]["concurrent"] != 12:
        raise ValueError("expected a dedicated project with 12 slots")
    key = app("transport", model("ok"), None, timeoutSeconds=25)
    rows = []

    def sample(network, mode, n, phase):
        start = counters()
        row = bridge(key, mode, n) if network == "bridge" else probe(ADMIN, key, network, mode, n)
        row.update(start=start, end=counters(), phase=phase)
        rows.append(row)
        path.write_text(json.dumps(rows, separators=(",", ":")), "utf8")
        print(phase, network, mode, row["outcomes"], row["rps"], flush=True)
        if row["outcomes"].get("ok", 0) < n*.7:
            raise RuntimeError("stop on excessive rejections")

    def update(previous, config):
        return request(QUOTA, dict(expectedRevision=previous["revision"], enabled=True,
                                   config=config), "PUT")

    turn = update(before, dict(before["config"], qps=100 if paced else 300, rpm=15000))
    try:
        if not paced:
            for batch in workload():
                sample(*batch)
        else:
            for i in range(4):
                for mode in (["keep8", "pace80"] if i % 2 == 0 else ["pace80", "keep8"]):
                    sample("forward", mode, 320, "round"+str(i))
            turn = update(turn, before["config"])
            time.sleep(61)
            for i in range(3):
                sample("forward", "pace45", 240, "round"+str(i))
    finally:
        # Do not overwrite an operator change if the revision has moved.
        update(turn, before["config"])
        if request(QUOTA)["config"] != before["config"]:
            raise RuntimeError("quota restoration failed")


def original(label):
    pressure_check.app = cache(pressure_check.app)
    pressure_check.model = cache(pressure_check.model)
    modes = [("short", ["16x96"]*6)]
    if label != "clean":
        modes.append(("reuse", ["k8x256"]*4))
    for name, levels in modes:
        path = Path("original19-"+label+"-"+name+".json")
        if path.exists():
            raise FileExistsError(path)
        start = counters()
        pressure_check.main(path, levels)
        end = counters()
        data = json.loads(path.read_text("utf8"))
        data.update(start=start, end=end)
        path.write_text(json.dumps(data, separators=(",", ":")), "utf8")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["matrix", "original", "paced"])
    parser.add_argument("arm", choices=sorted(NAMES)+["clean"])
    args = parser.parse_args()
    if BASE != "http://127.0.0.1:18187" or os.getenv("CW_SOAK") != "isolated":
        raise SystemExit("use a dedicated loopback lab")
    if args.arm == "clean" and args.mode != "original":
        parser.error("clean is the additional short connection control")
    if args.mode == "original":
        original(args.arm)
    else:
        capture(Path(args.mode+"19-"+args.arm+".json"), args.mode == "paced")


if __name__ == "__main__":
    main()
