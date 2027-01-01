"""Offline design references. Run with python scripts/design_check.py [--write]."""
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOC = ROOT / "docs/design.html"
SRC = ROOT / "server/src"
DB = SRC / "main/resources/db/migration"


def production_sources():
    """Current business, HTTP, shared types and remote adapters. Exclude demos and build trees."""
    folders = [ROOT / p for p in ("contracts/business-types", "cloudweave-common/core")]
    folders += [ROOT / "services" / domain for domain in (
        "domain-boot", "iam", "studio", "runtime", "model", "knowledge", "tool", "evaluation")]
    return sorted(p for module in folders for tree in ("business", "http", "main")
                  for p in (module / "src" / tree / "java").rglob("*.java"))


def observed_readers(names):
    """A lexical index of source mentions, not a database permission list."""
    readers = {key: [] for key in names}
    for file in production_sources():
        for table in set(re.findall(r"\bcw_[a-z_0-9]+\b", read(file))) & readers.keys():
            readers[table].append(file.relative_to(ROOT).as_posix())
    return readers


def read(p):
    return p.read_text(encoding="utf-8-sig")


def data(html, key):
    return json.loads(re.search(fr'id="{key}">([\s\S]*?)</script>', html)[1])


def sections(html):
    return [json.loads(s) for s in re.findall(r'data-stage>([\s\S]*?)</script>', html)]


def index(html):
    paths = {}
    for p in production_sources() + list(SRC.rglob("*.java")):
        assert p.name not in paths, p
        paths[p.name] = p
    for p in DB.glob("*.sql"):
        for name in re.findall(r"\bcreate\s+table\s+(?:if not exists )?(\w+)", read(p), re.I):
            paths[name] = p
    selected = {}
    ids = set()
    stages = sections(html)
    assert [s["no"] for s in stages] == list(range(75, 75+len(stages)))
    for stage in stages:
        for c in stage["items"]:
            slug = c["id"]
            assert slug not in ids and re.fullmatch("[a-z0-9-]+", slug), slug
            ids.add(slug)
            for key in ("flow", "blocks", "lab", "ask", "table", "source", "title", "lead"):
                assert c[key], (slug, key)
            assert len(c["flow"]) >= 3 and len(c["blocks"]) >= 4 and len(c["table"]) >= 4, slug
            assert all(len(row) == len(c["table"][0]) for row in c["table"]), slug
            assert all(len(row) == 2 for row in c["blocks"] + c["flow"] + c.get("branches", []))
            assert len(c["lab"]) == len(c["ask"]) == 2
            for ref in c["source"] + c["tables"]:
                key, _, symbol = ref.partition("#")
                assert key in paths, (slug, key)
                p = paths[key]
                selected[key] = p.relative_to(ROOT).as_posix()
                if symbol:
                    assert re.search(r"\b"+re.escape(symbol)+r"\s*\(", read(p)), (slug, ref)
            for _, url in c.get("links", []):
                if not url.startswith("#"):
                    assert (DOC.parent / url.split("#")[0]).is_file(), url
    for stage in stages:
        for c in stage["items"]:
            for _, url in c.get("links", []):
                if url.startswith("#"):
                    assert url[1:].split("/")[0] in ids, url
    return dict(sorted(selected.items()))


def schema_fingerprint():
    import hashlib
    files = sorted(DB.glob("V*.sql"))
    digest = hashlib.sha256()
    for p in files:
        digest.update((p.name+"\n"+read(p)+"\n").encode("utf-8"))
    return digest.hexdigest()


def verify_database(html):
    book = data(html, "schema")
    assert book["migrations"] == schema_fingerprint(), "Recheck schema using scripts/design_schema.sql"
    tables = book["tables"]
    ddl = {t: p.relative_to(ROOT).as_posix() for p in DB.glob("V*.sql")
           for t in re.findall(r"\bcreate\s+table\s+(?:if not exists )?(\w+)", read(p), re.I)}
    assert set(tables) == set(ddl)
    readers = observed_readers(tables)
    for name, table in tables.items():
        assert table["ddl"] == ddl[name] and table["note"] and table["domain"], name
        assert table["readers"] == readers[name], ("Stale source references", name)
        for ref in table["readers"]:
            assert name in read(ROOT/ref), (name, ref)
        for col, _, _, _ in table["cols"]:
            assert book["cols"].get(name+"."+col) or book["cols"].get(col), (name, col)
        for _, rule in table["rules"] or []:
            fk = re.search(r"REFERENCES (cw_\w+)", rule)
            if fk:
                assert fk[1] in tables, fk[1]
    if "--schema-json" in sys.argv:
        dump = json.loads(read(Path(sys.argv[sys.argv.index("--schema-json")+1])))
        assert tables.keys() == dump.keys()
        for name, row in dump.items():
            assert all(tables[name][k] == row[k] for k in ("cols","indexes","triggers","rules")), name
    print("Schema", len(tables), "tables", sum(len(t["cols"]) for t in tables.values()), "columns")

def routes():
    """Index the project's current literal MVC mappings. Reject unsupported aliases."""
    normalize = lambda path: re.sub(r"\{[^}]+\}", "{}", path)
    specs = {}
    for path in sorted((ROOT/"docs").glob("*.openapi.json")):
        doc = json.loads(read(path))
        root = doc.get("servers", [{"url":""}])[0]["url"]
        for endpoint, ops in doc["paths"].items():
            for method, op in ops.items():
                if method not in {"get", "put", "patch", "post", "delete"}:
                    continue
                key = method.upper()+" "+normalize(root + endpoint)
                assert key not in specs
                specs[key] = [path.name, op.get("summary", op.get("operationId","")),
                              list(op.get("responses",{}))]
    result = {}
    scim = re.search(r'String ROOT = "(.*?)"', read(next(p for p in production_sources() if p.name == "ScimSecurity.java")))[1]
    pattern = r"@(Request|Get|Post|Put|Patch|Delete)Mapping\b(?:\(([^)]*)\))?"
    for path in production_sources():
        raw = read(path)
        if not re.search(r"@RestController\b",raw):
            continue
        root = ""
        previous = 0
        for m in re.finditer(pattern,raw):
            # LoginApi.java also declares a project controller without a class prefix.
            if re.search(r"@RestController\b", raw[previous:m.start()]):
                root = ""
            previous = m.end()
            method = m[1].upper()
            attrs = m[2] or ""
            names = re.findall(r'"(/[^"]*)"',attrs)
            assert not attrs or len(names) == 1, (path, attrs)
            name = names[0].replace("\\\\","\\") if names else ""
            if "ScimSecurity.ROOT" in attrs:
                name = scim + name
            else:
                assert " + " not in attrs, attrs
            if method == "REQUEST":
                root = name
                continue
            signature = raw[m.end():].split("{",1)[0]
            signature = re.sub(r"//[^\n]*","",signature)
            signature = " ".join(signature.split())
            hit = re.search(r"([\w.<>, ?\[\]]+?)\s+(\w+)\s*\((.*)\)(?: throws [\w., ]+)?$",signature)
            assert hit, (path, signature)
            endpoint = root + name
            key = method+" "+normalize(endpoint)
            assert key not in result
            result[key] = {"method":method, "path":endpoint, "file":path.relative_to(ROOT).as_posix(),
                           "symbol":hit[2], "signature":signature, "spec":specs.pop(key,None)}
    assert not specs, list(specs)
    missing = [key for key, row in result.items() if not row["spec"]]
    assert not missing, ("Missing OpenAPI operations", missing)
    return [result[k] for k in sorted(result)]


def management():
    return json.loads(read(DOC.with_name("management.openapi.json")))


def verify_routes(html):
    actual = routes()
    assert data(html, "management") == management(), "Stale offline management schemas"
    assert data(html,"routes") == actual, "Review changed routes and authority, then use --write"
    print("Routes", len(actual), "of which OpenAPI", sum(bool(r["spec"]) for r in actual))

def gate():
    html = read(DOC)
    refs = index(html)
    if "--write" in sys.argv:
        text = json.dumps(refs, ensure_ascii=False, indent=1)
        html = re.sub(r'(?<=id="paths">)[\s\S]*?(?=</script>)', lambda m: text, html)
        schema = data(html, "schema")
        for name, files in observed_readers(schema["tables"]).items():
            schema["tables"][name]["readers"] = files
        database = json.dumps(schema, ensure_ascii=False, indent=1).replace("<", "\\u003c")
        html = re.sub(r'(?<=id="schema">)[\s\S]*?(?=</script>)', lambda m: database, html)
        api = json.dumps(routes(), ensure_ascii=False, indent=1).replace("<", "\\u003c")
        html = re.sub(r'(?<=id="routes">)[\s\S]*?(?=</script>)', lambda m: api, html)
        inline = json.dumps(management(), ensure_ascii=False, separators=(",", ":")).replace("<", "\\u003c")
        html = re.sub(r'(?<=id="management">)[\s\S]*?(?=</script>)', lambda m: inline, html)
        with DOC.open("w", encoding="utf-8", newline="\n") as f:
            f.write(html)
    assert refs == data(html, "paths"), "Run --write after checking source moves"
    guide = read(DOC.with_name("guide.html"))
    assert "应用 19 字段" not in guide and "不会自动在多个技能中语义匹配" not in guide
    spec = read(ROOT/"contracts/business-types/src/main/java/io/cloudweave/catalog/AgentSpec.java")
    members = re.search(r"record AgentSpec\(([\s\S]*?)\) \{", spec)[1]
    fields = re.findall(r"(\w+)\s*(?:,|$)", re.sub(r"@\w+\([^)]*\)", "", members))
    assert len(fields) == 20 and all(x in guide for x in fields), fields
    verify_database(html)
    verify_routes(html)
    sessions = json.loads(read(DOC.parent/"verification/learning-practice.json"))["sessions"]
    tickets = sessions["final"]["approvals"]
    assert [(a["approval"],a["run"],a["returned"],a["state"]) for a in tickets] == [
        ("fd2afc14","375475c9",1,"USED"),("df2c0859",None,0,"REJECTED")]
    assert all(a["revision"] == 3 and a["separate_actor"] for a in tickets)
    jobs = {x["job"]: (x["mode"], x["task"], x["live_runs"]) for k in ("final","career")
            for x in sessions[k]["jobs"]}
    assert jobs["8596719c"] == ("LIVE",0,3) and jobs["1818bccd"] == ("REPLAY",1,0)
    pressure = json.loads(read(DOC.parent/"verification/transport-saturation.json"))
    windows = []
    all_ms = []
    for w in pressure["windows"]:
        ms = sorted(int(k) for k, count in w["histogram"].items() for _ in range(count))
        assert len(ms) == w["success"]
        windows.append([len(ms), ms[(len(ms)*95-1)//100], ms[(len(ms)*99-1)//100]])
        all_ms.extend(ms)
    assert data(html,"minutes") == windows and len(windows) == 65
    assert len(all_ms) == 93275 and sorted(all_ms)[(len(all_ms)*99-1)//100] == 1012
    assert windows[51][2] == 2518
    readings = data(html, "readings")
    ids = {item["id"] for stage in sections(html) for item in stage["items"]}
    references = {(folder, file) for folder, file, _, _ in readings}
    assert len(references) == len(readings) == 51
    assert all(target in ids and why for _, _, target, why in readings)
    sources = {n for _, n in references}
    for stage in sections(html):
        for item in stage["items"]:
            for ref in item["refs"]:
                assert ref.split("/")[-1] in sources, ref
            for _, url in item.get("links", []):
                assert "://" not in url and not url.startswith(("/", "\\")), url
    if "--references" in sys.argv:
        folder = Path(sys.argv[sys.argv.index("--references")+1])
        local = {(group, path.name) for group in ("knowledge", "knowledge2")
                 for path in (folder/group).rglob("*.md")}
        assert local == references, local.symmetric_difference(references)
    print("Reference map", len(readings), "documents")
    if "--negative" in sys.argv:
        def must_fail(check, broken):
            assert broken != html
            try:
                check(broken)
            except AssertionError:
                return
            raise AssertionError("Invalid document passed "+check.__name__)
        must_fail(index, html.replace("RunApi.java#submit", "RunApi.java#noSuchMethodInThisClass"))
        must_fail(verify_routes, html.replace('"/v1/runs/{id}/events"', '"/v1/runs/{id}/wrong"'))
        must_fail(verify_routes, html.replace('"x-audience":"internal"', '"x-audience":"stale"'))
        must_fail(verify_database, html.replace(schema_fingerprint(), "out-of-date-schema"))
        print("PASS missing method, stale operation and migration changes detected")
    # EXTRA CHECKS
    print("PASS", len(sections(html)), "stages", sum(len(x["items"]) for x in sections(html)),
          "chapters", len(refs), "source targets")


if __name__ == "__main__":
    gate()
