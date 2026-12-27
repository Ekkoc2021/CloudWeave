"""Capture a single phase 20 arm on a pre-created disposable Docker lab. No provisioning."""
import argparse
import json
import os
import re
from urllib.parse import urlsplit
from pathlib import Path
import subprocess

from phase20_report import ARMS, summarize
from saturation_check import run
from smoke import BASE


def docker(*args, sql=None):
    return subprocess.run(["docker", *args], input=sql, capture_output=True, encoding="utf8",
                          check=True, timeout=120).stdout.strip()


def query(database, text):
    return docker("exec", "-i", "cw20-pg", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                  "-U", "cloudweave", "-d", database, sql=text)


def deployment(box, database, arm, digest):
    # Only read the three lab settings. Do not log Docker's environment or JDBC details.
    def setting(name):
        template = ('{{range .Config.Env}}{{if eq (index (split . "=") 0) "' + name
                    + '"}}{{println .}}{{end}}{{end}}')
        return docker("inspect", "-f", template, box).removeprefix(name+"=")

    jdbc = urlsplit(setting("CW_DB_URL").removeprefix("jdbc:"))
    if (jdbc.scheme != "postgresql" or jdbc.hostname != "cw20-pg" or jdbc.path != "/"+database
            or not re.fullmatch("[0-9a-f]{64}", digest)):
        raise SystemExit("Unexpected lab database or invalid JAR digest")
    config = json.loads(setting("SPRING_APPLICATION_JSON"))["cw"]
    mode, compact = ARMS["second" if arm == "soak" else arm]
    if (config["quota-window"] != mode or config["admission"]["compact"] is not compact
            or config["workers"] != 4 or config["queue-poll-ms"] != 80
            or not config["events"]["notify-enabled"]
            or setting("JAVA_TOOL_OPTIONS") != "-XX:CompileThresholdScaling=0.25"):
        raise SystemExit("Application settings differ from the lab arm")
    if docker("exec", box, "sha256sum", "/opt/cloudweave/app.jar").split()[0] != digest:
        raise SystemExit("Application JAR digest differs from the expected build")


def collect(database):
    groups = {}
    for key in ("a", "b", "pg"):
        lines = docker("exec", "cw20-"+key, "cat", "/sys/fs/cgroup/cpu.stat",
                       "/sys/fs/cgroup/memory.current").splitlines()
        cpu = {k: int(v) for k, v in (line.split() for line in lines[:-1])}
        memory = docker("exec", "cw20-"+key, "cat", "/sys/fs/cgroup/memory.stat",
                        "/sys/fs/cgroup/memory.events").splitlines()
        cpu["memory"] = {k: int(v) for k, v in (line.split() for line in memory)
                         if k in {"anon", "file", "kernel", "oom", "oom_kill", "high", "max",
                                  "workingset_refault_file"}}
        cpu["rssPlusCache"] = int(lines[-1])
        groups[key] = cpu
    groups["dbMiB"] = int(query(database, "select pg_database_size(current_database())/1048576"))
    db = query(database, """
        select json_build_object('xactCommit',xact_commit,'xactRollback',xact_rollback,
         'cacheHits',blks_hit,'diskBlocks',blks_read,'tempBytes',temp_bytes,'deadlocks',deadlocks,
         'activeRuns',(select count(*) from cw_run where status in ('queued','running')))
        from pg_stat_database where datname=current_database()
    """)
    return dict(cgroup=groups, db=json.loads(db))


def confirm(database):
    sql = Path(__file__).with_name("saturation_proof.sql").read_text("utf8")
    rows = query(database, sql).splitlines()
    fields = ["runs", "eventCount", "badStatus", "badAnswer", "missingEvents", "wrongTerminal", "queue"]
    proof = dict(zip(fields, map(int, rows[0].split("|")), strict=True))
    proof["deadlocks"], _, _, proof["databaseBytes"] = map(int, rows[1].split("|"))
    locks = []
    for row in rows[2:]:
        stage, part, n, mean, p50, p95, p99 = row.split("|")
        locks.append(dict(stage=stage, part=int(part), samples=int(n), mean_us=float(mean),
                          p50_us=int(p50), p95_us=int(p95), p99_us=int(p99)))
    return proof, locks


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("arm", choices=[*ARMS, "soak"])
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    if os.getenv("CW_SOAK") != "isolated" or BASE != "http://127.0.0.1:18187":
        raise SystemExit("Requires isolated loopback lab forwards")
    database = "cw20_"+args.arm
    image = {docker("inspect", "-f", "{{.Image}}", "cw20-"+k) for k in "ab"}
    if len(image) != 1 or query(database, "select count(*) from cw_run") != "0":
        raise SystemExit("Use two identical images and a fresh database")
    for replica in ("cw20-a", "cw20-b"):
        deployment(replica, database, args.arm, args.sha256)
    workload = 3000 if args.arm == "soak" else 180
    mode, compact = ARMS["second" if args.arm == "soak" else args.arm]
    run(workload, 12, args.output, lambda: collect(database))
    result = json.loads(args.output.read_text("utf8"))
    if args.arm == "soak":
        audit = Path(__file__).with_name("window_proof.sql").read_text("utf8")
        result["windowProof"] = json.loads(query(database, audit))
    result["lockTail"] = json.loads(query(database, Path(__file__).with_name("lock_tail.sql").read_text("utf8")))
    proof, locks = confirm(database)
    result.update(proof=proof, lockQuartiles=locks, revision=args.revision,
                  imageId=image.pop(), jarSha256=args.sha256, synthetic=True,
                  options=dict(quotaWindow=mode, compact=compact))
    result["computed"] = summarize(args.arm, result)
    args.output.write_text(json.dumps(result, separators=(",", ":"))+"\n", "utf8")


if __name__ == "__main__":
    main()
