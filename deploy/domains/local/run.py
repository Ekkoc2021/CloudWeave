"""Run seven domains on loopback with optional Runtime and Model replicas. See 130-replicas.html."""
import argparse
import base64
import copy
from collections import Counter
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from typing import NamedTuple
from urllib.parse import urlsplit
import zipfile

if __package__:
    from . import local_replicas as replicas
else:
    import local_replicas as replicas

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
HOST = "127.0.0.1"
DOMAINS = ("iam", "studio", "runtime", "model", "knowledge", "tool", "evaluation")
ONLINE_DOMAINS = ("runtime", "model", "knowledge", "tool")
ISOLATED_ONLINE = ("runtime", "model", "knowledge")
# Keep in sync with the explicit database allow-list in PrepareReservation.java.
LEDGER_PREFIXES = ("cw_accept87", "cw_schema_105final", "cw_schema_118a", "cw_tcc_test")
PORTS = {d: (58900 + i, 58910 + i) for i, d in enumerate(DOMAINS, 1)}
INSTANCE_PORTS = replicas.ports(PORTS, tuple(replicas.INTERFACES))
LEDGERS = {"runtime": ("cw_msr", 8), "model": ("cw_msm", 65536)}
STOP = threading.Event()


class Refused(Exception):
    """Messages contain only static labels and public operational metadata."""


def require(condition, message):
    if not condition:
        raise Refused(message)


def private_file(path):
    path = path.resolve()
    require(not path.is_relative_to(ROOT) and path.is_file(), "Expected a private file outside the checkout")
    return path.read_text(encoding="utf-8-sig").strip()


def ledgers(database, prefix=None):
    if prefix is not None:
        require(prefix in LEDGER_PREFIXES and database not in {prefix + "_r", prefix + "_m"},
                "Use a dedicated ledger pair provisioned by PrepareReservation")
    elif database in ("cw_accept87", "cw_schema_105final", "cw_schema_118a"):
        prefix = database
    if prefix:
        return {"runtime": (prefix + "_r", 8), "model": (prefix + "_m", 65536)}
    return LEDGERS


class Settings(NamedTuple):
    source: dict
    database: str
    passwords: dict
    nacos: dict
    isolated: bool
    reservations: dict
    deps: dict


def load(path):
    def unique(pairs):
        require(len(dict(pairs)) == len(pairs), "Duplicate JSON property")
        return dict(pairs)
    obj = json.loads(private_file(path), object_pairs_hook=unique)
    require(isinstance(obj, dict) and "$" + "{" not in json.dumps(obj), "Expected literal JSON object")
    return obj


def port(value):
    require(type(value) is int and 0 < value <= 65535, "Invalid local port")
    return value


def local_urls(obj):
    if isinstance(obj, dict):
        for key, value in obj.items():
            if key.lower() in {"url", "origin", "endpoint", "cw_chat_url", "cw_embed_url"}:
                url = urlsplit(value)
                require(url.scheme in {"http", "https"} and url.hostname == HOST and
                        url.username is None and "\\" not in value, "Expected HTTP(S) on 127.0.0.1")
            local_urls(value)
    elif isinstance(obj, list):
        for value in obj:
            local_urls(value)


def check_ticket_destinations(cw):
    """Mirror the Java pilot guard early. Never display the project, URI or token."""
    def keys(group):
        rows = cw.get(group, {}).get("destinations") or []
        for row in rows:
            uri = urlsplit(row["url"])
            yield row["project"], (uri.hostname, uri.port or (443 if uri.scheme == "https" else 80))

    probes = list(keys("inquiries"))
    for project, endpoint in keys("tickets"):
        require(all(key != project and host != endpoint for key, host in probes),
                "Read-only inquiry and ticket writes must use separate projects and endpoints")


def application(source):
    app = load(source)
    allowed = {"cw", "CW_CLUSTER_NAMESPACE", "CW_SETUP_TOKEN", "CW_ADMIN_TOKEN", "CW_USER_TOKEN",
               "CW_SCIM_TOKEN", "CW_SCIM_ISSUER",
               "CW_SECOND_TOKEN", "CW_ALLOWED_AGENTS", "CW_ALLOWED_KBS", "CW_MFA_KEY", "CW_REASONING_KEY",
               "CW_CHAT_KEY", "CW_EMBED_KEY", "CW_MODEL", "CW_EMBED_MODEL", "CW_CHAT_URL", "CW_EMBED_URL"}
    groups = {"redis", "rocket", "identity", "clients", "inference", "mcp", "enterprise", "operator-project",
              "tickets", "inquiries", "isolation", "evaluation", "events", "rerank", "notifications",
              "faq-routing", "model-pools", "workers", "assessment-workers", "worker-claims",
              "worker-drain-seconds", "worker-prepare-seconds", "release-cache", "retrieval-cache"}
    cw = app["cw"]
    workers = cw.get("workers", 6)
    reserved = cw.get("assessment-workers", 0)
    require(type(workers) is int and type(reserved) is int and 0 <= reserved < workers <= 128,
            "Local execution requires 0 <= assessment-workers < workers <= 128")
    require(set(app) <= allowed and set(cw) <= groups, "Unexpected application settings; see 98-start.html")
    for key in ("CW_CHAT_URL", "CW_EMBED_URL"):
        app.setdefault(key, "https://" + HOST)
    local_urls(app)
    check_ticket_destinations(cw)
    redis, rocket = cw["redis"], cw["rocket"]
    require(redis.setdefault("host", HOST) == HOST and redis["password"], "Expected authenticated local Redis")
    nameserver = re.fullmatch(r"127\.0\.0\.1:([0-9]{1,5})", rocket["nameserver"])
    require(nameserver and rocket.get("enabled", True) is True, "Expected enabled local RocketMQ")
    for group, key in ((redis, "namespace"), (rocket, "prefix")):
        value = group.setdefault(key, app.get("CW_CLUSTER_NAMESPACE", ""))
        require(re.fullmatch("[A-Za-z0-9_-]{1,45}", value), "Missing isolated Redis/MQ namespace")
    return app, {"Redis": port(redis.setdefault("port", 6379)), "RocketMQ nameserver": port(int(nameserver[1]))}


def settings(path):
    conf = load(path)
    home = path.resolve().parent
    app, deps = application(home / conf["application"])
    db = conf.get("database", "cw_split87")
    require(re.fullmatch("cw_[a-z0-9_]{1,36}", db) and db not in {"cw_msr", "cw_msm"}, "Invalid business database")
    passwords = (load(home / conf["roles"]) if "roles" in conf else
                 {d: os.environ.get(f"CW_{d.upper()}_DB_PASSWORD", "") for d in DOMAINS})
    require(set(passwords) == set(DOMAINS) and
            all(re.fullmatch("[a-zA-Z0-9_-]{32,128}", value) for value in passwords.values()),
            "Expected seven domain passwords matching database/run.py")
    isolated, direct = conf.get("isolated", False), conf.get("direct", False)
    require(type(isolated) is bool and direct is False, "Use isolated=true with Nacos service discovery")
    if isolated:
        require(re.fullmatch("cw_schema_[a-z0-9_]{1,26}", db) and "online" in conf,
                "Isolated mode requires a cw_schema_ database and the Online credential file")
    pairs = ledgers(db, conf.get("ledgerPrefix"))
    for name, _ in pairs.values():
        value = private_file(home / conf["reservation"] / (name + ".pw"))
        require(re.fullmatch("[0-9a-f]{64}", value), "Expected PrepareReservation local files")
        passwords[name] = value
    require(len(set(passwords.values())) == 9, "Database credentials must be distinct")
    if "online" in conf:
        online = load(home / conf["online"])
        expected = ISOLATED_ONLINE if isolated else ONLINE_DOMAINS
        require(not db.endswith("_online") and set(online) == set(expected)
                and all(isinstance(value, str) and re.fullmatch("[a-zA-Z0-9_-]{32,128}", value)
                        for value in online.values()), "Unexpected Online database credentials")
        if isolated:
            # Runtime's primary and auxiliary pool use the same restricted Online login.
            require(online["runtime"] == passwords["runtime"], "Runtime must use its Online role")
        passwords.update({"online_" + domain: value for domain, value in online.items()})
        require(len(set(passwords.values())) == (11 if isolated else 13), "Online credentials must be distinct")
    nacos = conf.get("nacos", {})
    require(nacos.get("username") and nacos.get("password"), "Missing Nacos credentials")
    deps["Nacos"] = port(nacos.get("port", 18848))
    deps["Nacos gRPC"] = port(deps["Nacos"] + 1000)
    deps["PostgreSQL"] = port(conf.get("postgres", 58487))
    deps["Seata TC"] = port(conf.get("tc", 18091))
    return Settings(app, db, passwords, nacos, isolated, pairs, deps)


def keys():
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat, PublicFormat
    private, peers = {}, []
    for domain in DOMAINS:
        key = Ed25519PrivateKey.generate()
        raw = key.private_bytes(Encoding.DER, PrivateFormat.PKCS8, NoEncryption())
        private[domain] = base64.b64encode(raw).decode("ascii")
        public = key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
        peers.append(domain + "=" + base64.b64encode(public).decode("ascii"))
    return {d: {"private": private[d], "peers": ",".join(peers)} for d in DOMAINS}


def configure(domain, folder, rpc, inputs, listeners=None):
    source, db, passwords, nacos, isolated, pairs, deps = inputs
    web, tri = listeners or PORTS[domain]
    app = copy.deepcopy(source)
    cw = app["cw"]
    if domain != "model":
        cw.pop("model-pools", None)
        cw.setdefault("inference", {})["backends"] = []
        app["CW_CHAT_KEY"] = app["CW_EMBED_KEY"] = ""
    if domain in {"iam", "model", "knowledge"}:
        cw["mcp"] = {"servers": [], "tools": []}
        cw["enterprise"] = {"http": [], "resources": [], "joints": []}
    name = "cw-" + domain
    jdbc = f"jdbc:postgresql://{HOST}:{deps['PostgreSQL']}/"
    cw["rpc"] = dict(rpc)
    if isolated:
        cw["isolated"] = {"enabled": True}
    if "online_" + domain in passwords:
        cw["online"] = {"enabled": True, "url": jdbc + db + "_online",
                        "username": db + "_online_" + domain, "password": passwords["online_" + domain]}
    primary = db + "_online" if isolated and domain == "runtime" else db
    app.update(CW_DB_URL=jdbc + primary, CW_DB_USER=primary + "_" + domain, CW_DB_PASSWORD=passwords[domain])
    app["server"] = {"address": HOST, "port": web}
    app["spring"] = {"application": {"name": name}, "flyway": {"enabled": False},
                     "datasource": {"hikari": {"maximum-pool-size": 12, "minimum-idle": 1}}}
    app["dubbo"] = {
        "application": {"register-mode": "interface", "protocol": "tri"},
        "registry": {
            "address": f"nacos://{HOST}:{deps['Nacos']}", "username": nacos["username"],
            "password": nacos["password"], "file": str(folder / "registry.cache")},
        "protocol": {"host": "localhost.", "port": tri, "threads": 16, "threadpool": "fixed"},
        "consumer": {"check": False},
    }
    app["logging"] = {"level": {"root": "WARN", "com.alibaba.nacos": "ERROR"}}
    app["seata"] = {"enabled": False}
    if domain in LEDGERS:
        ledger, limit = pairs[domain]
        cw["reservation"] = {"role": domain, "capacity": limit, "url": jdbc + ledger,
                             "username": ledger, "password": passwords[ledger]}
        group = "cw_production_group"
        app["seata"] = {"enabled": True, "application-id": name, "tx-service-group": group,
                        "enable-auto-data-source-proxy": False, "registry": {"type": "file"},
                        "config": {"type": "file"}, "service": {"vgroup-mapping": {group: "default"},
                        "grouplist": {"default": f"{HOST}:{deps['Seata TC']}"}}}
    return app


def environment():
    keep = {"SYSTEMROOT", "WINDIR", "COMSPEC", "TEMP", "TMP", "TMPDIR", "PATH", "LANG", "LC_ALL", "TZ"}
    return {k: v for k, v in os.environ.items() if k.upper() in keep}


def reachable(number):
    try:
        with socket.create_connection((HOST, number), timeout=0.7):
            return True
    except OSError:
        return False


def preflight(deps, nginx, instances=None):
    listeners = dict(instances or PORTS)
    if nginx:
        listeners["nginx"] = (58900,)
        require(nginx.is_file() and os.access(nginx, os.X_OK), "Missing Nginx executable")
    for name, pair in listeners.items():
        for number in pair:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
                if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                try:
                    sock.bind((HOST, number))
                except OSError:
                    raise Refused(f"{name} port {number} unavailable; no processes started") from None
    require({r[4][0] for r in socket.getaddrinfo("localhost.", None, socket.AF_INET)} == {HOST},
            "Dubbo localhost. must resolve to 127.0.0.1 over IPv4")
    for label, number in deps.items():
        require(reachable(number), f"{label} unreachable on {number}")
    home = os.environ.get("JAVA_HOME")
    java = shutil.which(str(Path(home) / "bin/java") if home else "java")
    require(java, "Missing JDK 21")
    release = Path(java).resolve().parents[1] / "release"
    if release.is_file():
        require(re.search(r'^JAVA_VERSION="21[."]', release.read_text(encoding="utf-8"), re.M), "Use JDK 21")
    jars = {}
    for domain in DOMAINS:
        jar = ROOT / "services" / domain / "target" / f"{domain}-1.0.0-SNAPSHOT.jar"
        require(jar.is_file() and zipfile.is_zipfile(jar), f"Missing or invalid {domain} executable jar")
        with zipfile.ZipFile(jar) as archive:
            require(f"BOOT-INF/classes/io/cloudweave/entry/{domain.title()}Application.class" in archive.namelist(),
                    f"Wrong entry point for {domain}")
        jars[domain] = jar
    return java, jars


def ready(domain):
    web, tri = INSTANCE_PORTS[domain]
    conn = http.client.HTTPConnection(HOST, web, timeout=1)
    try:
        conn.request("GET", "/actuator/health/readiness")
        response = conn.getresponse()
        return (response.status == 200 and json.loads(response.read(4096)).get("status") == "UP"
                and reachable(tri))
    except (OSError, http.client.HTTPException, ValueError, AttributeError):
        return False
    finally:
        conn.close()


CALLS = Counter()
INSTANCE_CALLS = Counter()
CALL_LOCK = threading.Lock()
SUCCESS = re.compile(rb"domain rpc=([a-z]+[.][a-zA-Z]+) from=([a-z]+) id=[0-9a-f-]{36} ok")


class Children(dict):
    def __init__(self, trace):
        super().__init__()
        self.trace = trace
        self.readers = []


def diagnostics(name, stream, trace=None):
    # Arbitrary application logs may contain credentials. Only emit fixed categories, once each.
    hints = {b"psqlexception": "PostgreSQL", b"flywayexception": "schema", b"jedisexception": "Redis",
             b"nacosexception": "Nacos", b"mqclientexception": "RocketMQ", b"bindexception": "bind",
             b"no provider": "Dubbo provider", b"rpc identity mismatch": "RPC identity",
             b"transactionexception": "Seata", b"outofmemoryerror": "JVM memory"}
    domain = replicas.owner(name)
    with stream:
        for raw in iter(lambda: stream.readline(8192), b""):
            if trace and domain in DOMAINS:
                trace.receive(domain, raw)
            match = SUCCESS.search(raw)
            if match and domain in DOMAINS and match[2].decode("ascii") in DOMAINS:
                caller, action = match[2].decode("ascii"), match[1].decode("ascii")
                with CALL_LOCK:
                    CALLS[f"{caller} -> {domain} / {action}"] += 1
                    INSTANCE_CALLS[f"{caller} -> {name} / {action}"] += 1
            missing = re.search(rb"required a bean of type '(io\.cloudweave\.[\w.$]+)'", raw)
            if missing:
                print(f"{name} missing {missing[1].decode('ascii')}", file=sys.stderr, flush=True)
            for marker in list(hints):
                if marker in raw.lower():
                    print(f"{name}: check {hints.pop(marker)}", file=sys.stderr, flush=True)


def spawn(children, name, folder, command, env):
    options = {}
    if os.name == "nt":
        if name in INSTANCE_PORTS:
            # An isolated hidden console lets us send Ctrl+C to just this JVM at shutdown.
            startup = subprocess.STARTUPINFO()
            startup.dwFlags |= subprocess.STARTF_USESHOWWINDOW
            startup.wShowWindow = subprocess.SW_HIDE
            options.update(creationflags=subprocess.CREATE_NEW_CONSOLE, startupinfo=startup)
        else:
            options.update(creationflags=subprocess.CREATE_NO_WINDOW)
    proc = subprocess.Popen(command, cwd=folder, env=env, stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **options)
    children[name] = proc
    reader = threading.Thread(target=diagnostics, args=(name, proc.stdout, children.trace), daemon=True)
    reader.start()
    children.readers.append(reader)
    print(f"Started {name} pid={proc.pid}", flush=True)


def request_shutdown(name, proc):
    if os.name == "nt" and name in INSTANCE_PORTS:
        # Detach from neither the supervisor's terminal nor the user's shell. Verify both PIDs
        # before broadcasting in the JVM's private console. TerminateProcess skips shutdown hooks.
        helper = """
import ctypes, os, sys, time
api = ctypes.windll.kernel32
target = int(sys.argv[1])
pids = (ctypes.c_uint32 * 2)()
if not api.AttachConsole(target) or not api.SetConsoleCtrlHandler(None, True):
    sys.exit(1)
if api.GetConsoleProcessList(pids, 2) != 2 or set(pids) != {target, os.getpid()}:
    sys.exit(1)
if not api.GenerateConsoleCtrlEvent(0, 0):
    sys.exit(1)
time.sleep(0.1)
"""
        result = subprocess.run([sys.executable, "-I", "-S", "-c", helper, str(proc.pid)],
                                creationflags=subprocess.CREATE_NO_WINDOW, env=environment(),
                                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, timeout=4)
        if result.returncode == 0:
            return
        print(f"{name}: private console unavailable, using terminate", file=sys.stderr)
    proc.terminate()


def stop(children):
    running = [(n, p) for n, p in reversed(list(children.items())) if p.poll() is None]
    for name, proc in running:
        try:
            request_shutdown(name, proc)
        except (OSError, subprocess.TimeoutExpired):
            if proc.poll() is None:
                proc.terminate()
    deadline = time.monotonic() + 40
    for name, proc in running:
        try:
            proc.wait(timeout=max(0, deadline - time.monotonic()))
        except subprocess.TimeoutExpired:
            print(f"{name}: shutdown timeout, using kill", file=sys.stderr)
            proc.kill()
            proc.wait()


def alive(children, tolerate_one=False):
    for name, process in children.items():
        other = children.get(replicas.sibling(name))
        if tolerate_one and other is not None and other.poll() is None:
            continue
        require(process.poll() is None, f"{name} exited; stopping this run")


def retire_markers(marker, instances):
    return {name: marker.with_name(marker.name + "." + name)
            for name in instances if replicas.sibling(name) in instances}


def retiring(controls, serving, retired):
    """Only act on an explicit marker after startup, with a healthy sibling taking over."""
    requested = {name for name, path in controls.items() if name not in retired and path.is_file()}
    return {name for name in requested if replicas.sibling(name) in serving - requested}


def supervise(children, timeout, gateway, marker, instances=None, discovery=None):
    instances = instances or PORTS
    controls = retire_markers(marker, instances)
    retired = set()
    degraded = set()
    deadline = time.monotonic() + timeout
    announced = False
    failed = 0
    while not STOP.is_set() and not marker.exists():
        alive(children, announced)
        serving = {name for name in instances if name not in retired
                   and (name not in children or children[name].poll() is None) and ready(name)}
        outgoing = retiring(controls, serving, retired) if announced else set()
        serving -= outgoing
        upstreams = {domain: tuple(pair[0] for name, pair in instances.items()
                                   if name in serving and replicas.owner(name) == domain)
                     for domain in DOMAINS}
        if announced:
            missing = [d for d in DOMAINS if not upstreams[d]]
        else:
            missing = [name for name in instances if name not in serving]
            if not missing and discovery and not discovery():
                missing.append("Nacos provider registrations")
        if not missing:
            if gateway:
                gateway(upstreams)
            for name in sorted(outgoing):
                retired.add(name)
                if children[name].poll() is None:
                    request_shutdown(name, children[name])
                    print(f"RETIRING: {name}", flush=True)
            unavailable = set(instances) - serving
            if degraded != unavailable:
                degraded = unavailable
                print("DEGRADED: " + ", ".join(sorted(degraded)) if degraded else "RESTORED: all instances",
                      flush=True)
        if "nginx" in children and not reachable(58900):
            missing.append("nginx")
        if missing:
            failed += 1
            expired = failed >= 3 if announced else time.monotonic() >= deadline
            require(not expired, "Not ready: " + ", ".join(missing))
        else:
            if not announced:
                if controls:
                    print(f"READY: {len(instances)} HTTP and Triple checks, replicas discovered. Ctrl+C to stop.",
                          flush=True)
                else:
                    print("READY: seven HTTP readiness checks and seven Triple listeners. Ctrl+C to stop.", flush=True)
            announced = True
            failed = 0
        for _ in range(10 if announced and not controls else 2):
            if STOP.wait(0.5) or marker.exists():
                return
            alive(children, announced)


def run(args):
    inputs = settings(args.config)
    selected = getattr(args, "replica", ())
    instances = replicas.ports(PORTS, selected)
    report = getattr(args, "rpc_report", None)
    if report:
        report = report.resolve()
        require(not report.is_relative_to(ROOT) and not report.exists() and report.parent.is_dir(),
                "Pick a new aggregate report file outside the checkout")
    marker = (args.stop_file or args.config.resolve().with_name("domains.stop")).resolve()
    trace_file = getattr(args, "trace_report", None)
    if trace_file:
        trace_file = trace_file.resolve()
        require(not trace_file.is_relative_to(ROOT) and trace_file.parent.is_dir() and not trace_file.exists()
                and trace_file != marker and trace_file != report, "Pick a new private trace file outside the checkout")
    require(not marker.is_relative_to(ROOT) and marker.parent.is_dir() and not marker.exists() and marker != report,
            "Stop marker exists or its location is invalid; use a new path outside the checkout")
    for signal_file in retire_markers(marker, instances).values():
        require(not signal_file.exists() and not signal_file.is_symlink() and signal_file not in (trace_file, report),
                "Replica retirement marker exists or overlaps with a report")
    java, jars = preflight(inputs.deps, args.nginx, instances)
    rpc = keys()
    if args.check:
        print("PASS: settings, packages, port availability and local dependency TCP checks")
        return
    with tempfile.TemporaryDirectory(prefix="cw-local-", dir=args.config.resolve().parent) as tmp:
        root = Path(tmp)
        trace = None
        if trace_file:
            from trace_sink import TraceWriter
            trace = TraceWriter(trace_file, ROOT)
        children = Children(trace)
        edge = replicas.Gateway(root, args.nginx, environment()) if selected and args.nginx else None

        def gateway(upstreams):
            if edge:
                if edge.configure(upstreams):
                    spawn(children, "nginx", root, edge.command, edge.env)
                return
            if "nginx" in children:
                return
            for sub in ("logs", "conf", "temp"):
                (root / sub).mkdir()
            for file in ("nginx.conf", "routes.conf"):
                shutil.copyfile(HERE.parent / "edge" / file, root / "conf" / file)
            spawn(children, "nginx", root, [str(args.nginx.resolve()), "-p", root.as_posix() + "/",
                                            "-c", "conf/nginx.conf"], environment())

        def discovery():
            members = {domain: [instances[domain][1], instances[domain + "-2"][1]] for domain in selected}
            return replicas.discovered(inputs.nacos, inputs.deps["Nacos"], members)

        try:
            for name, pair in instances.items():
                if STOP.is_set() or marker.exists():
                    return
                alive(children)
                domain = replicas.owner(name)
                folder = root / name
                folder.mkdir()
                app = configure(domain, folder, rpc[domain], inputs, pair)
                if trace:
                    app["logging"]["level"]["io.cloudweave.telemetry"] = "INFO"
                    app["cw"]["observability"] = {"log-sample-rate": 1.0}
                if report:
                    app["logging"]["level"]["io.cloudweave.transport.Channel"] = "DEBUG"
                env = environment()
                env.update(CW_PORT=str(pair[0]), CW_WORKERS="3", CW_NODE_LANE="ALL",
                           SPRING_APPLICATION_JSON=json.dumps(app, ensure_ascii=False, separators=(",", ":")))
                command = [java, "-Ddubbo.application.service-discovery.migration=FORCE_INTERFACE",
                           "-Djava.net.preferIPv4Stack=true", "-Xms48m", "-Xmx320m", "-XX:ActiveProcessorCount=2",
                           "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Duser.home=" + str(folder),
                           "--add-opens=java.base/java.lang=ALL-UNNAMED", "-Dfile.encoding=UTF-8", "-jar", str(jars[domain])]
                spawn(children, name, folder, command, env)
                STOP.wait(0.6)
            supervise(children, args.timeout, gateway if args.nginx else None, marker, instances,
                      discovery if selected else None)
        finally:
            try:
                if edge and "nginx" in children:
                    try:
                        edge.retire(children["nginx"])
                    except (OSError, RuntimeError, subprocess.TimeoutExpired):
                        print("Nginx graceful quit failed, stopping the owned process", file=sys.stderr)
                stop(children)
            finally:
                for reader in children.readers:
                    reader.join(timeout=1)
                if trace:
                    trace.close()
                    print(f"Trace spans: saved={trace.written} dropped={trace.dropped}", flush=True)
            if report:
                with CALL_LOCK, report.open("x", encoding="utf-8") as out:
                    summary = {"completedRpc": dict(CALLS)}
                    if selected:
                        summary["instanceRpc"] = dict(INSTANCE_CALLS)
                    json.dump(summary, out, indent=2, sort_keys=True)
                    out.write("\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rpc-report", type=Path, help="Write only successful RPC counts on shutdown")
    parser.add_argument("--trace-report", type=Path, help="Collect up to 100000 sanitized spans as private JSON Lines")
    parser.add_argument("--config", type=Path, help="Path to an external local JSON configuration")
    parser.add_argument("--nginx", type=Path, help="Also manage this Nginx executable on 58900")
    parser.add_argument("--stop-file", type=Path, help="Stop when this file appears (default: domains.stop beside config)")
    parser.add_argument("--timeout", type=int, default=240, help="Seconds to wait for startup readiness")
    parser.add_argument("--replica", action="append", choices=sorted(replicas.INTERFACES), default=[],
                        help="Add a second local JVM for this domain, once per domain")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="Preflight only; no service processes")
    mode.add_argument("--dry-run", action="store_true", help="Print plan only; no files, secrets or connections")
    args = parser.parse_args()
    if len(set(args.replica)) != len(args.replica):
        parser.error("Specify each --replica domain at most once")
    if args.dry_run:
        for name, (web, tri) in replicas.ports(PORTS, args.replica).items():
            ledger = LEDGERS.get(replicas.owner(name), ('-',))[0]
            print(f"{name}: {HOST} HTTP={web} tri={tri} reservation={ledger}")
        print("58900 managed" if args.nginx else "58900 external")
        return 0
    if not args.config or args.timeout <= 0:
        parser.error("Provide --config and a positive --timeout")
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: STOP.set())
    try:
        run(args)
        return 0
    except Refused as error:
        print(str(error), file=sys.stderr)
    except ImportError:
        print("Install cryptography for this Python interpreter", file=sys.stderr)
    except Exception as error:
        print(f"Check local files, JSON fields and executables ({type(error).__name__})", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
