"""Apply the seven extensions to a NEW disposable project and optionally run verification."""
import argparse
import os
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PATCH = ROOT / "labs/85-extensions/changes.patch"


def prepare(target):
    if target == ROOT or ROOT in target.parents:
        raise SystemExit("Choose a new directory outside the source tree")
    target.mkdir(parents=True, exist_ok=False)
    # Use tracked paths from the working tree, never copy credentials, references or build output.
    paths = subprocess.check_output([
        "git", "ls-files", "-z", "--", "server", "web", "scripts", "docs/*.html", "docs/verification/*-example.json"
    ], cwd=ROOT).decode("utf8").split("\0")
    for name in filter(None, paths):
        if name.startswith("docs/") and not re.fullmatch(r"docs/(?:[^/]+\.html|verification/[\w-]+-example\.json)", name):
            continue
        src = ROOT / name
        if src.is_symlink() or not src.resolve().is_relative_to(ROOT):
            raise SystemExit("Unexpected link: " + name)
        dest = target / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, dest)
    # A nested Git repository isolates git apply even when target is inside another checkout.
    subprocess.run(["git", "init", "-q"], cwd=target, check=True)
    for args in (["--check"], []):
        subprocess.run(["git", "-c", "core.autocrlf=false", "apply", "--whitespace=error",
                        *args, str(PATCH)], cwd=target, check=True)
    print("Extensions ready:", target, flush=True)


def verify(target, opts):
    if not (os.getenv("CW_DB_TEST") == "true" and
            re.fullmatch(r"jdbc:postgresql://(?:127\.0\.0\.1|localhost):\d+/cwtest[a-z0-9_]+",
                         os.getenv("CW_DB_URL", ""))):
        raise SystemExit("Set CW_DB_TEST=true and CW_DB_URL to a dedicated loopback database named cwtest...")
    cmd = [opts.maven, "-B", "-ntp", "-f", "server/pom.xml"]
    if opts.offline:
        cmd.append("-o")
    if opts.repo:
        cmd.append("-Dmaven.repo.local=" + str(opts.repo.resolve()))
    if opts.media:
        cmd.append("-Dmedia.fixture=" + str(opts.media.resolve()))
    if not opts.full:
        cmd.append("-Dtest=Lab85*,InvocationDatabaseTest")
    # Keep project and Spring overrides from redirecting tests to a shared data source.
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(("CW_", "SPRING_", "FLYWAY_", "MAVEN_ARGS", "MAVEN_OPTS",
                                         "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"))
           or k.upper() in {"CW_DB_TEST", "CW_DB_URL", "CW_DB_USER", "CW_DB_PASSWORD"}}
    subprocess.run(cmd + ["clean", "package"], cwd=target, check=True, env=env)
    reports = target / "server/target/surefire-reports"
    labs = [ET.parse(p).getroot() for p in reports.glob("TEST-*.xml")
            if "Lab85" in p.name or p.name.endswith(".InvocationDatabaseTest.xml")]
    names = {suite.attrib["name"].split(".")[-1] for suite in labs}
    expected = {"Lab85" + x + "Test" for x in (
        "Provider", "Reranker", "OrderTool", "ApprovalRule", "Messages", "Retrieval",
        "Selection", "FirstTool", "FirstToolDatabase")} | {"InvocationDatabaseTest"}
    if names != expected or any(int(s.attrib["skipped"]) or not int(s.attrib["tests"]) for s in labs):
        raise SystemExit(f"Check missing or skipped extension tests: {expected - names}")
    print("Extension and approval suites passed:", sum(int(s.attrib["tests"]) for s in labs))
    if opts.browser:
        subprocess.run(["node", "scripts/lab85_retrieval.cjs"], cwd=target, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, help="new directory, defaults to a temporary path")
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--maven", default=shutil.which("mvn") or "mvn")
    parser.add_argument("--repo", type=Path)
    parser.add_argument("--media", type=Path)
    for flag in ("offline", "full", "browser"):
        parser.add_argument("--" + flag, action="store_true")
    opts = parser.parse_args()
    target = (opts.out or Path(tempfile.mkdtemp(prefix="cw85-")) / "lab").resolve()
    prepare(target)
    if not opts.prepare_only:
        verify(target, opts)


if __name__ == "__main__":
    main()
