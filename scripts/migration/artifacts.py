"""Inspect deployable jars. A package rename or runtime bean filter cannot hide leaks."""
from pathlib import Path
from io import BytesIO
from zipfile import ZipFile
import re

ROOT = Path(__file__).resolve().parents[2]
SERVICES = "iam studio runtime model knowledge tool evaluation".split()
PREFIX = "BOOT-INF/classes/"


def verify():
    seen = {}
    for name in SERVICES:
        folder = ROOT / "services" / name
        source = folder / "src/business/java"
        files = list(source.rglob("*.java"))
        if not files:
            raise ValueError(f"{name} missing owned business sources")
        expected = set()
        for file in files:
            classes = re.findall(r"^(?:public |abstract |final |sealed |non-sealed )*(?:class|record|interface|enum) (\w+)",
                                 file.read_text(encoding="utf-8"), re.M)
            expected.update(PREFIX + file.parent.relative_to(source).as_posix() + "/" + c + ".class" for c in classes)
        for item in expected:
            if item in seen:
                raise ValueError(f"{name} and {seen[item]} both own {item}")
            seen[item] = name
        with ZipFile(folder / "target" / f"{name}-1.0.0-SNAPSHOT.jar") as jar:
            contents = set(jar.namelist())
        if expected - contents:
            raise ValueError(f"{name} missing {expected - contents}")
        for module, allowed in {"business-kernel": (), "execution-plans": ("runtime", "studio"),
                                "release-gate": ("evaluation", "studio")}.items():
            present = any(entry.startswith(f"BOOT-INF/lib/{module}-") for entry in contents)
            if present != (name in allowed):
                raise ValueError(f"{name} has incorrect ownership of {module}")
        print(f"{name}: {len(files)} sources, {len(expected)} compiled top-level types")
    for name in SERVICES:
        with ZipFile(ROOT / "services" / name / "target" / f"{name}-1.0.0-SNAPSHOT.jar") as jar:
            leaks = [entry for entry in jar.namelist() if entry in seen and seen[entry] != name]
            for path in jar.namelist():
                if not path.startswith("BOOT-INF/lib/") or not path.endswith(".jar"):
                    continue
                with ZipFile(BytesIO(jar.read(path))) as dependency:
                    for entry in dependency.namelist():
                        if entry.startswith("io/cloudweave/") and PREFIX + entry in seen:
                            leaks.append(f"{path}!{entry}")
            if leaks:
                raise ValueError(f"{name} includes foreign classes {leaks}")
    for java in (ROOT / "cloudweave-common").glob("*/src/main/java/**/*.java"):
        if re.search(r"^@(?:Rest)?Controller\b", java.read_text(encoding="utf8"), re.M):
            raise ValueError(f"Controller must have one owner: {java.name}")


if __name__ == "__main__":
    verify()
