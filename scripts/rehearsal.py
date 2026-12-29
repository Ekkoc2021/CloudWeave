"""Disposable CloudWeave lab. Docker on a Linux host, no published ports or external models."""
from pathlib import Path
import argparse
import json
import os
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
FINAL = os.environ.get("CW_LAB_SERIES") == "54"
PREFIX = "cw54" if FINAL else "cw2530"
NETWORK = PREFIX + "-test"
DB = PREFIX + "-pg"
IMAGE = PREFIX + "-app:drill"
HARDEN = ["--read-only", "--security-opt", "no-new-privileges", "--cap-drop", "ALL",
          "--user", "65532:65532", "--tmpfs", "/tmp:rw,nosuid,nodev,size=72m,mode=1777"]
LABEL = "cloudweave.lab=stage54" if FINAL else "cloudweave.lab=stages25-30"


def docker(*args, data=b"", show=False):
    result = subprocess.run(["docker", *args], input=data, check=True, stdout=subprocess.PIPE)
    return result.stdout.decode().strip()


def settings(values):
    if any(not value or "\n" in value or "\r" in value for value in values.values()):
        raise ValueError("Lab environment values must be single-line and non-empty")
    return "".join(f"{key}={value}\n" for key, value in values.items()).encode()


def provision(run):
    timing = ["-c", "track_wal_io_timing=on", "-c", "track_io_timing=on"] if (
        FINAL and os.getenv("CW_LAB_WAL_TIMING") == "1") else []
    run("network", "create", "--internal", "--label", LABEL, NETWORK)
    run("run", "--pull=never", "-d", "--name", DB, "--network", NETWORK, "--label", LABEL,
        "--cpus", "1.4", "--memory", "640m" if FINAL else "880m", "--pids-limit", "160",
        "--env-file", "/dev/stdin", "-v", "/var/lib/postgresql/data",
        os.environ["CW_LAB_PG"], "-c", "shared_preload_libraries=pg_stat_statements", *timing,
        data=settings(dict(POSTGRES_USER="cloudweave", POSTGRES_DB="cloudweave",
                           POSTGRES_PASSWORD=os.environ["CW_DB_PASSWORD"])), show=False)
    time.sleep(5)
    run("exec", DB, "psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", "cloudweave",
        "-c", "create extension pg_stat_statements")


def fixtures():
    # Only synthetic receipts and counts are reachable over the private bridge.
    def module(filename):
        return (ROOT/"scripts"/filename).read_text("utf8")
    arm = os.getenv("CW_LAB_TOOL_HTTP", "reuse") if FINAL else "legacy"
    hold = int(os.getenv("CW_LAB_HOLD_MS", 0)) if FINAL else 0
    if arm not in ("legacy", "close", "keep", "reuse") or not 0 <= hold <= 100:
        raise ValueError("Unknown transport arm or diagnostic delay")
    return f"""
import threading, types, http.server
model=types.ModuleType('chat')
http_tool=types.ModuleType('tool')
exec({module("model_fixture.py")!r}, model.__dict__)
exec({module("http_fixture.py")!r}, http_tool.__dict__)
audit=types.ModuleType("audit")
exec({module("fixture_receipts.py")!r},audit.__dict__)
Lookup, Counter = audit.handlers(http_tool,{arm!r},{hold})
for port,handler in [(18194,model.Handler),(18196,Lookup)]:
    server=http.server.ThreadingHTTPServer(('127.0.0.1',port),handler)
    threading.Thread(target=server.serve_forever,daemon=True).start()
http.server.ThreadingHTTPServer(('0.0.0.0',18198),Counter).serve_forever()
"""


def replica(run, slot):
    if slot not in ("a", "b"):
        raise ValueError("expected lab slot a or b")
    name = PREFIX+"-"+slot
    config = json.loads((ROOT/"deploy/test-resilience.json").read_text("utf8"))
    extra = json.loads((ROOT/"deploy/test-studio.json").read_text("utf8"))["cw"]
    cw = config["cw"]
    cw["enterprise"] = extra["enterprise"]
    # A second tenant gets only the deterministic chat double, never the tool registry.
    backends = cw["inference"]["backends"]
    chat = next(b for b in backends if b["alias"] == "lab")
    backends.append(dict(chat, project="line-b", allowedModels=["ok"]))
    cw["mcp"].update(extra["mcp"])
    cw.update({"operator-project": "line-a", "workers": 4, "queue-poll-ms": 80,
               "quota-window": "SECOND", "events": {"notify-enabled": True}})
    env = {key: os.environ[key] for key in (
        "CW_DB_PASSWORD", "CW_ADMIN_TOKEN", "CW_USER_TOKEN", "CW_SECOND_TOKEN")}
    if FINAL:
        mode = os.getenv("CW_LAB_CLIENT", "SHARED")
        if mode not in ("SHARED", "ISOLATED"):
            raise ValueError("Unknown HTTP client mode")
        for op in cw["enterprise"]["http"]:
            op["connectionMode"] = mode
        cw["clients"] = [
            dict(project=p, client=c, user=u, admin=a, token=os.environ[t])
            for p, c, u, a, t in [
                ("line-a", "console", "maintainer", True, "CW_ADMIN_TOKEN"),
                ("line-a", "portal", "staff", False, "CW_USER_TOKEN"),
                ("line-b", "console", "maintainer", True, "CW_SECOND_TOKEN"),
                ("line-a", "audit", "inspector", True, "CW_REVIEW_TOKEN")]]
        cw["evaluation"] = {"plans-enabled": True, "plans-tick-ms": 1000,
                            "plans-min-seconds": 1, "alerts-tick-ms": 1000}
    env.update(CW_BIND="0.0.0.0", CW_DB_URL=f"jdbc:postgresql://{DB}:5432/cloudweave",
               CW_CHAT_KEY="fixture-only", CW_EMBED_KEY="fixture-only",
               SPRING_APPLICATION_JSON=json.dumps(config, separators=(",", ":")),
               SPRING_FLYWAY_ENABLED="true" if slot == "a" else "false")
    run("run", "--pull=never", "-d", "--name", name, "--label", LABEL, "--network", NETWORK,
        "--cpus", "1.0", "--memory", "656m" if FINAL else "760m", "--pids-limit", "160", *HARDEN,
        "--env-file", "/dev/stdin", IMAGE, data=settings(env), show=False)
    sidecar(run, slot)


def sidecar(run, slot):
    if slot not in ("a", "b"):
        raise ValueError("unexpected fixture slot")
    name = PREFIX+"-"+slot
    run("run", "--pull=never", "-d", "--name", name+"-fixture", "--label", LABEL,
        "--network", "container:"+name, "--cpus", "0.3", "--memory", "96m",
        "--pids-limit", "64", *HARDEN, os.environ["CW_LAB_PY"],
        "python", "-IB", "-c", fixtures(), show=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["database", "a", "b", "fixture-a", "fixture-b"])
    action = parser.parse_args().action
    if action == "database":
        provision(docker)
    elif action.startswith("fixture-"):
        if not FINAL:
            raise SystemExit("Only the stage 54 lab supports fixture-only starts")
        sidecar(docker, action[-1])
    else:
        replica(docker, action)


if __name__ == "__main__":
    main()
