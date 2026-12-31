"""Rehearse a V42 cutover on a dedicated local database. No psql required."""
import argparse
import csv
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
DOMAINS = ("iam", "studio", "model", "runtime", "knowledge", "tool", "evaluation")
DRIVERS = ("postgresql-", "flyway-core-", "flyway-database-postgresql-", "jackson-", "gson-")


def inventory():
    with (ROOT / "scripts/migration/ownership.tsv").open(encoding="utf-8-sig") as stream:
        rows = list(csv.DictReader(stream, delimiter="\t"))
    actual = [r["resource"] for r in rows]
    if len(actual) != len(set(actual)):
        raise ValueError("Duplicate interface or object in ownership.tsv")
    domains = set(DOMAINS)
    for row in rows:
        if not set(row["owner"].split("+")) <= domains:
            raise ValueError("Unknown domain in " + row["resource"])
    jobs = sum(path.startswith("JOB ") for path in actual)
    apis = sum(path.startswith(("GET ", "POST ", "DELETE ", "PUT ", "PATCH ")) for path in actual)
    if (apis, jobs) != (218, 23):
        raise ValueError("Surface drift. Review routes and workers before cutover")
    with (HERE / "access.tsv").open(encoding="utf-8") as stream:
        matrix = list(csv.DictReader(stream, delimiter="\t"))
    expected = {r["resource"][6:]: r["owner"] for r in rows if r["resource"].startswith("TABLE ")}
    if set(expected) != {r["table"] for r in matrix} or len(expected) != len(matrix):
        raise ValueError("Table list changed; review access.tsv before cutover")
    for row in matrix:
        if row["home"] not in expected[row["table"]].split("+"):
            raise ValueError("Ownership drift for " + row["table"])
    print(f"ownership.tsv: HTTP={apis} JOB={jobs} TABLE={len(expected)}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("bootstrap", "migrate", "verify", "rollback", "audit", "rehearse", "refresh"))
    parser.add_argument("database", type=lambda name: validate(name, r"cw_[a-z0-9_]{1,36}"))
    parser.add_argument("--jar", required=True, type=Path, help="Trusted CloudWeave executable Spring Boot jar")
    args = parser.parse_args()
    inventory()
    env = os.environ.copy()
    for name in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(name, None)
    port = int(env.get("CW_DB_PORT", "58487"))
    if not 0 < port <= 65535 or not env.get("CW_DB_USER") or not env.get("CW_DB_PASSWORD"):
        parser.error("Provide CW_DB_PORT, CW_DB_USER and CW_DB_PASSWORD")
    if args.action not in ("rollback", "audit"):
        passwords = [env.get("CW_" + d.upper() + "_DB_PASSWORD", "") for d in DOMAINS]
        if (len(set(passwords)) != len(DOMAINS) or env["CW_DB_PASSWORD"] in passwords
                or not all(re.fullmatch(r"[a-zA-Z0-9_-]{32,128}", p) for p in passwords)):
            parser.error("Provide seven distinct CW_<DOMAIN>_DB_PASSWORD values (32–128 URL-safe characters)")
    java = str(Path(env["JAVA_HOME"]) / "bin" / "java") if "JAVA_HOME" in env else "java"
    with tempfile.TemporaryDirectory(prefix="cw-domain-") as tmp:
        with zipfile.ZipFile(args.jar) as jar:
            for entry in jar.namelist():
                name = Path(entry).name
                if (entry == "BOOT-INF/lib/" + name and name.startswith(DRIVERS) and name.endswith(".jar")):
                    (Path(tmp) / name).write_bytes(jar.read(entry))
        subprocess.run([java, "-Dfile.encoding=UTF-8", "-cp", str(Path(tmp) / "*"),
                        "Cutover.java", args.action, args.database, str(port)],
                       cwd=HERE, env=env, check=True)


def validate(value, pattern):
    if not re.fullmatch(pattern, value):
        raise argparse.ArgumentTypeError("Expected a lowercase cw_ database name")
    return value


if __name__ == "__main__":
    main()
