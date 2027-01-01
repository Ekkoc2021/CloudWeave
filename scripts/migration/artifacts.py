"""Check class ownership and static SQL in deployable jars, including inactive beans.

Runtime-assembled identifiers still require database-level privilege checks.
"""
from pathlib import Path
from io import BytesIO
from zipfile import ZipFile
import csv
import re
import struct

ROOT = Path(__file__).resolve().parents[2]
SERVICES = "iam studio runtime model knowledge tool evaluation".split()
PREFIX = "BOOT-INF/classes/"
CLASS = re.compile(r"(?:BOOT-INF/classes/)?(?:META-INF/versions/\d+/)?(io/cloudweave/.+\.class)$")
SQL = re.compile(r"\b(?:from|join|using|into|update|truncate|table|copy|references)\b")
NON_CODE = re.compile(r"'(?:''|[^'])*'|--[^\n]*|/\*.*?\*/", re.S)
TABLE = re.compile(r"\bcw_[a-z0-9_]+\b")
# Local projections and delivery tables created by deploy/domains/isolated/Layout.java
# are additional to the original V42 inventory. Repeated names such as cw_domain_outbox
# resolve to the caller's own schema. Check explicit schema qualifiers separately.
SUPPORT = {
    "cw_work_cursor": "iam", "cw_audit_receipt": "iam",
    "cw_project_rate": "model", "cw_assessment_delivery": "evaluation",
    "cw_ingest_delivery": "knowledge", "cw_event_body": "runtime",
    "cw_release_snapshot": "runtime", "cw_event_erasure": "runtime",
    "cw_source_access": "runtime", "cw_flow_access": "runtime", "cw_request_second": "runtime",
}
LOCAL_SCHEMA = re.compile(r'\b(' + '|'.join(SERVICES) + r')"?\s*\.\s*"?(cw_\w+)\b')
MARKER_WRITE = re.compile(
    r'\b(?:update|insert\s+into|delete\s+from|merge\s+into|truncate(?:\s+table)?|alter\s+table|drop\s+table)'
    r'\s+(?:only\s+)?(?:online\s*\.\s*)?cw_online_owner\b')


def table_owners():
    owners = {}
    with Path(__file__).with_name("ownership.tsv").open(encoding="utf-8-sig") as stream:
        for row in csv.DictReader(stream, delimiter="\t"):
            if row["resource"].startswith("TABLE "):
                table = row["resource"][6:]
                if table in owners or row["owner"] not in SERVICES or not TABLE.fullmatch(table):
                    raise ValueError(f"Invalid or ambiguous table owner for {table}")
                owners[table] = row["owner"]
    if len(owners) != 82:
        raise ValueError("Review changed table inventory")
    return owners


# JVM class-file constant pool (JVMS 4.4). Long and double occupy two slots.
WIDTH = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4,
         15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}


def sql_tables(data, path, domain=None):
    """Scan individual literals, including mapper annotations and concatenation recipes."""
    if len(data) < 10 or data[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError(f"Invalid class: {path}")
    count, = struct.unpack_from(">H", data, 8)
    if count == 0:
        raise ValueError(f"Invalid constant pool in {path}")
    index, offset = 1, 10
    tables = set()
    while index < count:
        tag = data[offset] if offset < len(data) else None
        offset += 1
        if tag == 1 and offset + 2 <= len(data):
            size, = struct.unpack_from(">H", data, offset)
            offset += 2
            # SQL keywords and ledger identifiers use the ASCII subset of modified UTF-8.
            value = data[offset:offset + size].lower()
            if b"cw_" in value:
                # Ignore literal arguments to has_table_privilege and other catalog checks.
                statement = NON_CODE.sub(" ", value.decode("latin1"))
                if SQL.search(statement):
                    for schema, table in LOCAL_SCHEMA.findall(statement):
                        if domain and schema != domain:
                            raise ValueError(f"{domain} includes foreign SQL in {path}: schema {schema}.{table}")
                    if MARKER_WRITE.search(statement.replace('"', '')):
                        raise ValueError(f"Activation marker is read-only in {path}")
                    tables.update(TABLE.findall(statement))
            offset += size
        elif tag in WIDTH:
            offset += WIDTH[tag]
        else:
            raise ValueError(f"Invalid constant pool tag in {path}")
        if offset > len(data):
            raise ValueError(f"Truncated constant pool in {path}")
        index += 2 if tag in (5, 6) else 1
    return tables


def inspect_jar(jar, domain, seen, owners, prefix=""):
    for entry in jar.infolist():
        path = prefix + entry.filename
        if entry.filename.endswith(".jar"):
            with ZipFile(BytesIO(jar.read(entry))) as nested:
                inspect_jar(nested, domain, seen, owners, path + "!")
            continue
        match = CLASS.fullmatch(entry.filename)
        if not match:
            continue
        owner = seen.get(PREFIX + match[1].partition("$")[0].removesuffix(".class") + ".class")
        if owner and (prefix or owner != domain):
            raise ValueError(f"{domain} includes foreign class {path} owned by {owner}")
        for table in sorted(sql_tables(jar.read(entry), path, domain)):
            owner = owners.get(table) or SUPPORT.get(table)
            if owner and owner != domain:
                raise ValueError(f"{domain} includes foreign SQL in {path}: {table} owned by {owner}")
            if table in {"cw_work_outbox", "cw_work_index"} and domain not in {"tool", "runtime"}:
                raise ValueError(f"Unexpected work queue in {domain}: {path}")
            if table.startswith("cw_reservation") and domain not in {"model", "runtime"}:
                raise ValueError(f"Unexpected TCC store in {domain}: {path}")


def owned_types(source, files):
    expected = set()
    for file in files:
        classes = re.findall(r"^(?:public |abstract |final |sealed |non-sealed )*(?:class|record|interface|enum) (\w+)",
                             file.read_text(encoding="utf-8"), re.M)
        expected.update(PREFIX + file.parent.relative_to(source).as_posix() + "/" + c + ".class" for c in classes)
    return expected


def verify():
    owners = table_owners()
    seen = {}
    for name in SERVICES:
        folder = ROOT / "services" / name
        source = folder / "src/business/java"
        files = list(source.rglob("*.java"))
        if not files:
            raise ValueError(f"{name} missing owned business sources")
        business = owned_types(source, files)
        tcc_source = folder / "src/tcc/java"
        tcc = owned_types(tcc_source, tcc_source.rglob("*.java"))
        expected = business | tcc
        for item in expected:
            if item in seen:
                raise ValueError(f"{name} and {seen[item]} both own {item}")
            seen[item] = name
        with ZipFile(folder / "target" / f"{name}-1.0.0-SNAPSHOT.jar") as jar:
            contents = set(jar.namelist())
        if expected - contents:
            raise ValueError(f"{name} missing {expected - contents}")
        for module in ("business-kernel", "execution-plans", "release-gate", "transaction-bridge"):
            if any(entry.startswith(f"BOOT-INF/lib/{module}-") for entry in contents):
                raise ValueError(f"{name} includes shared implementation {module}")
        print(f"{name}: {len(files)} sources, {len(business)} compiled top-level types, {len(tcc)} TCC types")
    for name in SERVICES:
        with ZipFile(ROOT / "services" / name / "target" / f"{name}-1.0.0-SNAPSHOT.jar") as jar:
            inspect_jar(jar, name, seen, owners)
    print(f"Verified class and SQL ownership for {len(owners)} tables across {len(SERVICES)} jars and dependencies")
    for java in (ROOT / "cloudweave-common").glob("*/src/main/java/**/*.java"):
        if re.search(r"^@(?:Rest)?Controller\b", java.read_text(encoding="utf8"), re.M):
            raise ValueError(f"Controller must have one owner: {java.name}")


if __name__ == "__main__":
    verify()
