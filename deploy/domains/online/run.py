"""Local V42 Online handoff. Run with an independent test database on loopback."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
DOMAINS = ("model", "runtime", "knowledge", "tool")


def passwords(path: Path, setup: bool):
    path = path.resolve()
    if path.is_relative_to(HERE.parents[2]) or not path.parent.is_dir():
        raise ValueError("Create a private directory outside the repository")
    if setup and not path.exists():
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as target:
            json.dump({name: secrets.token_urlsafe(40) for name in DOMAINS}, target)
    values = json.loads(path.read_text(encoding="utf-8-sig"))
    if (not isinstance(values, dict) or set(values) != set(DOMAINS)
            or any(not isinstance(v, str) or not re.fullmatch("[a-zA-Z0-9_-]{32,128}", v)
                   for v in values.values()) or len(set(values.values())) != len(DOMAINS)):
        raise ValueError("Four distinct Online passwords are required")
    return values


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("activate", "verify", "restore-events", "rollback"))
    parser.add_argument("--batch-size", type=int, default=128, help="Events restored per transaction (1-1000)")
    parser.add_argument("database", help="Existing local V42 management database")
    parser.add_argument("--roles", type=Path, required=True, help="Private Online JSON credentials")
    parser.add_argument("--driver", type=Path, required=True, help="Trusted PostgreSQL JDBC 42.7.x jar")
    args = parser.parse_args()
    if not 1 <= args.batch_size <= 1000:
        parser.error("Expected 1 to 1000 events per batch")
    if not re.fullmatch("cw_[a-z0-9_]{1,36}", args.database) or args.database.endswith("_online"):
        parser.error("Expected a cw_ management database")
    env = os.environ.copy()
    if (not args.driver.is_file() or not env.get("CW_DB_USER") or not env.get("CW_DB_PASSWORD")
            or not 0 < int(env.get("CW_DB_PORT", "58487")) < 65536):
        parser.error("Check JDBC driver and CW_DB_USER, CW_DB_PASSWORD, CW_DB_PORT")
    roles = passwords(args.roles, args.action == "activate")
    if env["CW_DB_PASSWORD"] in roles.values():
        parser.error("Do not reuse administrative credentials")
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    for key, value in roles.items():
        env["CW_ONLINE_" + key.upper() + "_PASSWORD"] = value
    def jdk(name):
        return str(Path(env["JAVA_HOME"]) / "bin" / name) if "JAVA_HOME" in env else name

    driver = str(args.driver.resolve())
    with tempfile.TemporaryDirectory(prefix="cw-handoff-") as classes:
        compile_code = subprocess.run([jdk("javac"), "-encoding", "UTF-8", "-proc:none", "-d", classes,
                                       "-cp", driver, "OnlineCutover.java", "RestoreEvents.java"],
                                      env=env, cwd=HERE).returncode
        if compile_code:
            return compile_code
        return subprocess.run([jdk("java"), "-Dfile.encoding=UTF-8", "-cp", classes + os.pathsep + driver,
                               "OnlineCutover", args.action, args.database,
                               env.get("CW_DB_PORT", "58487"), str(args.batch_size)], env=env, cwd=HERE).returncode


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, TypeError):
        sys.exit("Check the private roles path, JSON structure, database settings and JDK")
