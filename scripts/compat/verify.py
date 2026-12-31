"""Full migration acceptance. Do not point this at existing business systems."""
from argparse import ArgumentParser
from pathlib import Path
import json
import os
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
TESTS = {
    "compat-rpc": {"TripleTransportTest": 5},
    "compat-data": {"MapperContractTest": 1, "PostgresCompatibilityTest": 8},
    "compat-stack": {"MiddlewareIT": 2, "ModelGraphTest": 2},
    "compat-parser": {"ParserInteropTest": 5},
    "compat-tcc": {"ProbeLedgerTest": 3, "TccCoordinatorTest": 2},
}
REQUIRED = """
    CW_COMPAT_DB_URL CW_COMPAT_DB_USER CW_COMPAT_DB_PASSWORD CW_COMPAT_VECTOR
    CW_PROBE_NACOS_PORT DUBBO_REGISTRY_USERNAME DUBBO_REGISTRY_PASSWORD
    CW_PROBE_REDIS_PORT CW_PROBE_NAMESERVER CW_PARSER_PYTHON CW_COMPAT_TC_PORT
    CW_AUDIT_TC_URL CW_AUDIT_TC_USER CW_AUDIT_TC_PASSWORD
""".split()


def validate(env):
    missing = [k for k in REQUIRED if not env.get(k, "").strip()]
    if missing:
        raise ValueError("Missing isolated fixture variables: " + ", ".join(missing))
    if env["CW_COMPAT_VECTOR"] != "true":
        raise ValueError("Full verification requires CW_COMPAT_VECTOR=true")
    for name in ("CW_COMPAT_DB_URL", "CW_AUDIT_TC_URL"):
        if not env[name].startswith("jdbc:postgresql://127.0.0.1:"):
            raise ValueError(name + " must point to a disposable local PostgreSQL instance")
    if env["CW_COMPAT_DB_URL"] == env["CW_AUDIT_TC_URL"]:
        raise ValueError("Use distinct databases for TC and business tests")
    if not Path(env["CW_PARSER_PYTHON"]).is_file():
        raise ValueError("CW_PARSER_PYTHON must name the interpreter in the prepared virtualenv")


def collect(root):
    report = {}
    for module, suites in TESTS.items():
        folder = root / "services" / module / "target/surefire-reports"
        cases = {}
        for xml in sorted(folder.glob("TEST-*.xml")):
            result = ET.parse(xml).getroot()
            name = result.attrib["name"].split(".")[-1]
            if name in cases or name not in suites:
                raise ValueError(f"Review unexpected test suite {module}/{name}")
            if any(int(result.attrib[key]) for key in ("errors", "failures", "skipped")):
                raise ValueError(f"Non-passing results in {module}/{name}")
            tests = [case.attrib["name"] for case in result.findall("testcase")]
            if len(tests) != int(result.attrib["tests"]) or len(set(tests)) < suites[name]:
                raise ValueError(f"Missing cases in {module}/{name}")
            cases[name] = sorted(tests)
        if cases.keys() != suites.keys():
            raise ValueError(f"Missing {module} suites: {sorted(suites.keys() - cases.keys())}")
        report[module] = cases
    return report


def run():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--nginx", type=Path, required=True)
    parser.add_argument("--maven", default=shutil.which("mvn"), help="Maven 3.9 executable")
    parser.add_argument("--settings", type=Path)
    args = parser.parse_args()
    output = ROOT / "target/compat-verification.json"
    output.unlink(missing_ok=True)
    validate(os.environ)
    if not args.maven:
        raise ValueError("Missing Maven executable")
    nginx = args.nginx.resolve(strict=True)
    args_mvn = [args.maven, "-B", "-ntp", "-Pfull-validation"]
    if args.settings:
        args_mvn.extend(["-s", str(args.settings.resolve(strict=True))])
    py = [sys.executable, "-B"]
    subprocess.run([*py, "scripts/migration/guard.py"], cwd=ROOT, check=True)
    subprocess.run([*py, "-m", "unittest", "discover", "-s", "scripts/migration"], cwd=ROOT, check=True)
    subprocess.run([*args_mvn, "clean", "verify"], cwd=ROOT, check=True)
    report = collect(ROOT)
    subprocess.run([*py, "scripts/compat/gateway/verify.py", str(nginx)], cwd=ROOT, check=True)
    output.parent.mkdir(exist_ok=True)
    output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(f"Full validation passed. Maven cases: {sum(len(t) for s in report.values() for t in s.values())}")


if __name__ == "__main__":
    try:
        run()
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        sys.exit(f"Validation stopped: {exc}")
