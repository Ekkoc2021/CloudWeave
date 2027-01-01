"""Build a pair of FRESH V42 PostgreSQL databases on loopback. Never rewrites an existing pair."""
import argparse
import csv
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
DOMAINS = ("iam", "studio", "model", "runtime", "knowledge", "tool", "evaluation")
DRIVERS = ("postgresql-", "flyway-core-", "flyway-database-postgresql-", "jackson-", "gson-")


def credentials(home, create):
    if create:
        home.mkdir(mode=0o700, parents=True, exist_ok=False)
        primary = {d: secrets.token_urlsafe(32) for d in DOMAINS}
        online = {d: secrets.token_urlsafe(32) for d in ("model", "knowledge")}
        online["runtime"] = primary["runtime"]
        for name, value in (("roles", primary), ("online", online)):
            with os.fdopen(os.open(home / (name + ".json"), os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as f:
                json.dump(value, f)
    roles = json.loads((home / "roles.json").read_text(encoding="utf-8"))
    online = json.loads((home / "online.json").read_text(encoding="utf-8"))
    if set(roles) != set(DOMAINS) or set(online) != {"runtime", "model", "knowledge"} or online["runtime"] != roles["runtime"]:
        raise ValueError("Invalid credential files")
    result = {**roles, "online_model": online["model"], "online_knowledge": online["knowledge"]}
    if len(set(result.values())) != 9 or not all(re.fullmatch("[a-zA-Z0-9_-]{32,128}", p) for p in result.values()):
        raise ValueError("Invalid or reused role password")
    return {"CW_" + domain.upper() + "_DB_PASSWORD": secret for domain, secret in result.items()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("bootstrap", "rehearse", "verify"))
    parser.add_argument("database")
    parser.add_argument("--jar", required=True, type=Path, help="Trusted CloudWeave Spring Boot executable")
    parser.add_argument("--home", type=Path, required=True, help="Private, external, new directory (existing for verify)")
    args = parser.parse_args()
    home = args.home.resolve()
    if (home.is_relative_to(HERE.parents[2]) or args.database.endswith("_online")
            or not re.fullmatch(r"cw_schema_[a-z0-9_]{1,26}", args.database)):
        parser.error("Use a private directory outside this checkout and a new cw_schema_ database name")
    with (HERE / "../database/access.tsv").open(encoding="utf-8-sig") as stream:
        matrix = list(csv.DictReader(stream, delimiter="\t"))
    with (HERE.parents[2] / "scripts/migration/ownership.tsv").open(encoding="utf-8-sig") as stream:
        expected = {row["resource"][6:]: row["owner"].split("+") for row in csv.DictReader(stream, delimiter="\t")
                    if row["resource"].startswith("TABLE ")}
    if len(expected) != 82 or set(expected) != {r["table"] for r in matrix} or len(matrix) != 82:
        parser.error("Review V42 ownership before provisioning")
    for row in matrix:
        if row["home"] not in expected[row["table"]]:
            parser.error("Home domain drift for " + row["table"])
    env = os.environ.copy()
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    port = int(env.get("CW_DB_PORT", "0"))
    if not 0 < port <= 65535 or not env.get("CW_DB_USER") or not env.get("CW_DB_PASSWORD"):
        parser.error("Provide CW_DB_PORT, CW_DB_USER and CW_DB_PASSWORD")
    java_bin = Path(env["JAVA_HOME"]) / "bin" if env.get("JAVA_HOME") else Path()
    with tempfile.TemporaryDirectory(prefix="cw-store-") as tmp:
        with zipfile.ZipFile(args.jar) as jar:
            for entry in jar.namelist():
                name = Path(entry).name
                if entry == "BOOT-INF/lib/" + name and name.startswith(DRIVERS) and name.endswith(".jar"):
                    (Path(tmp) / name).write_bytes(jar.read(entry))
        cp = str(Path(tmp) / "*") + os.pathsep + tmp
        subprocess.run([str(java_bin / "javac"), "-encoding", "UTF-8", "-cp", cp, "-d", tmp,
                        *sorted(p.name for p in HERE.glob("*.java"))], cwd=HERE, env=env, check=True)
        env.update(credentials(home, args.action != "verify"))
        subprocess.run([str(java_bin / "java"), "-Dfile.encoding=UTF-8", "-cp", cp, "Isolation", args.action,
                        args.database, str(port), str(home)], cwd=HERE, env=env, check=True)


if __name__ == "__main__":
    main()
