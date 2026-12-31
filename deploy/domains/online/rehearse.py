"""Create one fresh local synthetic pair and assert the complete handoff / restore / rollback."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys

HERE = Path(__file__).resolve().parent
DOMAINS = ("iam", "studio", "model", "runtime", "knowledge", "tool", "evaluation")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", help="Fresh dedicated cw_schema_105... database")
    parser.add_argument("--private", required=True, type=Path, help="New private directory outside the checkout")
    parser.add_argument("--jar", required=True, type=Path, help="Trusted executable CloudWeave V42 JAR")
    parser.add_argument("--driver", required=True, type=Path, help="Trusted PostgreSQL 42.7.x driver")
    args = parser.parse_args()
    home = args.private.resolve()
    db = args.database
    if (not re.fullmatch("cw_schema_105[a-z0-9_]{1,22}", db) or db.endswith("_online")
            or home.is_relative_to(HERE.parents[2]) or home.exists()
            or not args.jar.is_file() or not args.driver.is_file()):
        parser.error("Choose a fresh lab, a new private directory and trusted local jars")
    home.mkdir(mode=0o700)
    roles = {domain: secrets.token_urlsafe(40) for domain in DOMAINS}
    (home / "roles.json").write_text(json.dumps(roles), encoding="utf-8")
    env = os.environ.copy()
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    env.update({"CW_" + domain.upper() + "_DB_PASSWORD": password for domain, password in roles.items()})
    online = home / "online.json"
    java = str(Path(env["JAVA_HOME"]) / "bin" / "java") if "JAVA_HOME" in env else "java"

    def step(label, command, refusal=None):
        result = subprocess.run(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        # Deliberately keep credentials, environment, JDBC diagnostics and event data out of the report.
        if ((refusal is None and result.returncode != 0) or
                (refusal is not None and (result.returncode == 0 or refusal.encode() not in result.stdout))):
            raise SystemExit("FAIL " + label + ". Keep applications stopped and inspect the lab.")
        print("PASS", label, "refused as expected" if refusal else "", flush=True)

    def layout(action, refusal=None):
        step("V42 " + action, [sys.executable, "-B", HERE.parent / "database/run.py", action, db,
                              "--jar", args.jar.resolve()], refusal)

    def run(action, refusal=None):
        step("Online " + action, [sys.executable, "-B", HERE / "run.py", action, db, "--roles", online,
                                  "--driver", args.driver.resolve(), "--batch-size", "1"], refusal)

    def fixture(action):
        if online.exists():
            env.update({"CW_ONLINE_" + domain.upper() + "_PASSWORD": password
                        for domain, password in json.loads(online.read_text()).items()})
        step("Fixture " + action, [java, "-Dfile.encoding=UTF-8", "-cp", args.driver.resolve(),
                                    HERE / "Rehearsal.java", db, action])

    # CREATE DATABASE rejects an existing name before any fixture can execute.
    layout("bootstrap")
    fixture("seed")
    run("activate")
    layout("verify")
    for operation in ("migrate", "refresh", "rollback"):
        layout(operation, "Complete the Online rollback")
    fixture("exercise")
    run("activate")
    run("verify")
    run("rollback", "Restore archived answer.delta")
    run("restore-events", "Missing or invalid Online payload")
    run("rollback", "Restore archived answer.delta")
    run("activate", "Finish the interrupted rollback")
    fixture("repair")
    run("restore-events")
    run("restore-events")
    fixture("restored")
    run("rollback")
    fixture("returned")
    run("rollback")
    run("verify")
    layout("verify")
    print("PASS synthetic handoff. The dedicated pair remains in RETURNED state.")


if __name__ == "__main__":
    main()
