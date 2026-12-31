"""Check the Maven split without starting a service or contacting a registry."""
from collections import Counter
from pathlib import Path
import csv
import re
import xml.etree.ElementTree as xml

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("iam", "studio", "runtime", "model", "knowledge", "tool", "evaluation")


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def verify():
    modules = {e.text for e in xml.parse(ROOT / "pom.xml").findall(".//{*}module")}
    with (ROOT / "scripts/migration/ownership.tsv").open(encoding="utf-8-sig") as source:
        rows = list(csv.DictReader(source, delimiter="\t"))
    verbs = {"GET", "POST", "PUT", "DELETE", "PATCH"}
    http = Counter()
    jobs = set()
    seen = set()
    for row in rows:
        item = row["resource"].removeprefix("PAGE ")
        key = re.sub(r"\{[^}/]+}", "{}", item)
        require(key not in seen, f"Ambiguous mapping {item}")
        seen.add(key)
        owners = set(row["owner"].split("+"))
        require(owners <= set(SERVICES), f"Unknown owners for {item}")
        if item.split()[0] in verbs:
            require(len(owners) == 1, f"HTTP routes have exactly one owner: {item}")
            if not row["resource"].startswith("PAGE "):
                http.update(owners)
        if item.startswith("JOB "):
            jobs.add(item)
    for name in SERVICES:
        path = ROOT / "services" / name
        require(f"services/{name}" in modules and http[name], f"Missing service {name}")
        deps = {e.text for e in xml.parse(path / "pom.xml").findall(".//{*}dependency/{*}artifactId")}
        require("domain-boot" in deps and not deps.intersection(SERVICES), f"Implementation import in {name}")
        require(("reservation" in deps) == (name in ("runtime", "model")), f"TCC owner {name}")
        java = path / "src/main/java"
        entry = (java / f"io/cloudweave/entry/{name.capitalize()}Application.java").read_text(encoding="utf8")
        require(f'DomainApplication.start("{name}", args)' in entry, f"Wrong identity {name}")
        require(any("DomainApplication.expose(" in p.read_text(encoding="utf8")
                    for p in java.rglob("*Endpoint.java")), f"Missing provider {name}")
    print(f"domains={len(SERVICES)} routes={sum(http.values())} jobs={len(jobs)}")
    print(" ".join(f"{name}={http[name]}" for name in SERVICES))


if __name__ == "__main__":
    verify()
