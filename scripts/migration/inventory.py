"""Extract the legacy surface without starting Spring, resolving dependencies or reading secrets."""

from dataclasses import dataclass, field
from hashlib import sha256
import json
from pathlib import Path
import re
from urllib.parse import urlsplit


ROOT = Path(__file__).resolve().parents[2]
JAVA = Path("server/src/main/java/io/cloudweave")
SQL = Path("server/src/main/resources/db/migration")
METHODS = {"get", "put", "post", "delete", "options", "head", "patch", "trace"}
# MVC page forwards are tested separately from the published API.
PAGES = {"GET /apps/{key}": "独立 Agent 页，保留入口及转发行为"}


@dataclass
class Item:
    kind: str
    origin: str
    title: str = ""
    references: set = field(default_factory=set)


@dataclass
class Inventory:
    items: dict = field(default_factory=dict)
    checksums: dict = field(default_factory=dict)

    def add(self, key, item):
        if key in self.items:
            raise ValueError(f"Duplicate key {key}")
        self.items[key] = item

    def fingerprint(self, path, text):
        self.checksums[path.name] = sha256(text.encode("utf-8")).hexdigest()


def read(path):
    return path.read_text(encoding="utf-8-sig")


def normalized(key):
    """Compare route shapes, while keeping the public placeholder names in the ledger."""
    return re.sub(r"\{[^{}]+\}", "{}", key)


def put_route(routes, key, value):
    shape = normalized(key)
    if shape in routes:
        raise ValueError(f"Duplicate route shape {shape}")
    routes[shape] = value


def unique_pairs(pairs):
    data = {}
    for key, value in pairs:
        if key in data:
            raise ValueError(f"Duplicate JSON key {key}")
        data[key] = value
    return data


def load_openapi(root, inventory):
    routes = {}
    for path in sorted((root / "docs").glob("*.openapi.json")):
        spec = json.loads(read(path), object_pairs_hook=unique_pairs)
        wire = json.dumps(spec, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        inventory.fingerprint(path, wire)
        for endpoint, item in spec["paths"].items():
            if "$ref" in item or not endpoint.startswith("/"):
                raise ValueError(f"Unsupported path in {path.name}: {endpoint}")
            for method, op in item.items():
                if method not in METHODS:
                    continue
                servers = op.get("servers", item.get("servers", spec.get("servers", [{"url": "/"}])))
                if len(servers) != 1:
                    raise ValueError(f"Review server choices in {path.name}")
                prefix = urlsplit(servers[0]["url"]).path.rstrip("/")
                if "{" in prefix:
                    raise ValueError(f"Review server variables in {path.name}")
                key = f"{method.upper()} {prefix}{endpoint}"
                put_route(routes, key, key)
                inventory.add(key, Item("API", path.name, op["summary"]))
    return routes


# A narrow source scanner for this repository's existing mapping idioms.
# Stop on new mapping conventions instead of fabricating a path.
MAPPING = re.compile(r"^\s*@(?:(?:Rest)?Controller\b|(\w+)Mapping\b(?:\(([^)]*)\))?)", re.M)
SCHEDULE = re.compile(
    r'^\s*@Scheduled\s*\(([^)]*)\)\s*'
    r'(?:@\w+(?:\([^)]*\))?\s*)*(?:(?:public|protected|synchronized|final)\s+)*'
    r'void\s+(\w+)\s*\(\s*\)', re.M)
ROLE = re.compile(r'@(?:[\w.]+\.)?RunsOn\([\w.]+\.Role\.(\w+)\)')


def mapped_path(raw, constants):
    if not raw:
        return ""
    value = re.sub(r"^\s*(?:value|path)\s*=\s*", "", raw.strip())
    for name, prefix in constants.items():
        if value.startswith(name + " + "):
            value = '"' + prefix + value[len(name + " + ") + 1:]
    match = re.fullmatch(r'"([^"]+)"(?:\s*,\s*(?:consumes|produces)\s*=.*)?', value, re.S)
    if not match or not match[1].startswith("/"):
        raise ValueError(f"Review MVC mapping: {raw}")
    return match[1]


def load_java(root, inventory):
    base = root / JAVA
    sources = [base, *sorted(root.glob("cloudweave-common/*/src/main/java/io/cloudweave")),
               root / "contracts/business-types/src/main/java/io/cloudweave"]
    for source_set in ("business", "main", "http", "tcc"):
        sources += sorted(root.glob(f"services/*/src/{source_set}/java/io/cloudweave"))
    files = {}
    for folder in sources:
        for path in folder.rglob("*.java"):
            source = path.relative_to(folder).as_posix()
            if source in files:
                raise ValueError(f"Duplicate business source {source}")
            files[source] = path
    security = read(files["identity/ScimSecurity.java"])
    constants = {"ScimSecurity.ROOT": re.search(r'\bROOT\s*=\s*"([^"]+)"', security)[1]}
    routes = {}
    for source, path in sorted(files.items()):
        text = read(path)
        prefix = ""
        for method, raw in MAPPING.findall(text):
            if not method:  # Two controllers share LoginApi.java.
                prefix = ""
                continue
            suffix = mapped_path(raw, constants)
            if method == "Request" and not prefix:
                prefix = suffix
                continue
            if method.lower() not in METHODS:
                raise ValueError(f"Review MVC annotation in {source}")
            key = f"{method.upper()} {prefix}{suffix}"
            put_route(routes, key, (key, source))
        # Fully qualified annotations would otherwise evade the narrow scanner.
        if re.search(r"^\s*@[\w.]+\.(?:Scheduled|\w+Mapping)\b", text, re.M):
            raise ValueError(f"Review fully qualified annotation in {source}")
        jobs = SCHEDULE.findall(text)
        if len(jobs) != len(re.findall(r'^\s*@Scheduled\b', text, re.M)):
            raise ValueError(f"Review @Scheduled declaration in {source}")
        role = ROLE.search(text)
        for timing, name in jobs:
            key = "JOB " + source[:-5].replace("/", ".") + "#" + name
            label = role[1] if role else "未限角色"
            inventory.add(key, Item("JOB", source, label + " · " + " ".join(timing.split())))
    return routes


def link_routes(inventory, api, java):
    for page, title in PAGES.items():
        entry, source = java.pop(normalized(page))
        inventory.add("PAGE " + entry, Item("PAGE", source, title))
    if set(api) != set(java):
        raise ValueError(f"OpenAPI only {sorted(set(api)-set(java))}, MVC only {sorted(set(java)-set(api))}")
    for shape, key in api.items():
        mapping, source = java[shape]
        item = inventory.items[key]
        item.origin += " · " + source
        if mapping != key:
            item.origin += " · " + mapping


def load_tables(root, inventory):
    # Versioned DDL in this project uses unquoted names and no schema prefix.
    migrations = sorted((root / SQL).glob("V*.sql"), key=lambda p: int(p.name.split("__")[0][1:]))
    for path in migrations:
        text = read(path)
        inventory.fingerprint(path, text)
        ddl = re.sub(r"--[^\n]*|/\*.*?\*/|\$\$.*?\$\$", "", text.lower(), flags=re.S)
        if re.search(r"\bdrop\s+table\b|\balter\s+table\b[^;]*\brename\s+to\b", ddl):
            raise ValueError(f"Review table removal or rename in {path.name}")
        for op, name, body in re.findall(
                r"\b(create|alter)\s+table\s+(?:if not exists\s+)?(\w+)\s*([^;]*);", ddl):
            if not name.startswith("cw_"):
                raise ValueError(f"Review DDL name {name} in {path.name}")
            key = "TABLE " + name
            if op == "create":
                inventory.add(key, Item("TABLE", path.name))
            inventory.items[key].references.update(re.findall(r"\breferences\s+(\w+)", body))


def scan(root=ROOT):
    inventory = Inventory()
    api = load_openapi(root, inventory)
    java = load_java(root, inventory)
    link_routes(inventory, api, java)
    load_tables(root, inventory)
    return inventory
