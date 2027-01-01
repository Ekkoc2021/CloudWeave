"""Loopback-only discovery and gateway controls for the optional two-instance rehearsal."""
import http.client
import json
import os
from pathlib import Path
import runpy
import subprocess
from urllib.parse import urlencode

EDGE = Path(__file__).resolve().parent.parent / "edge"
INTERFACES = {"runtime": "Runs", "model": "Models"}
HOST = "127.0.0.1"


def owner(name):
    return name.removesuffix("-2")


def sibling(name):
    return owner(name) if name.endswith("-2") else name + "-2"


def ports(base, selected):
    """Leave all seven existing listeners unchanged. Pair HTTP and Triple by the same offset."""
    if set(selected) - INTERFACES.keys() or len(selected) != len(set(selected)):
        raise ValueError("Choose runtime or model at most once each")
    result = dict(base)
    for name in selected:
        web, tri = base[name]
        result[name + "-2"] = web + 20, tri + 20
    return result


def _json(port, route, form=None, token=None):
    # No URL redirects, environment proxy or logging of credentials.
    conn = http.client.HTTPConnection(HOST, port, timeout=2)
    try:
        headers = {"accessToken": token} if token else {}
        if form:
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        conn.request("POST" if form else "GET", route, urlencode(form) if form else None, headers)
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError("Discovery check unavailable")
        return json.loads(response.read(512 * 1024))
    finally:
        conn.close()


def discovered(nacos, port, members):
    """Verify the actual Dubbo interface registration before announcing a two-instance domain."""
    try:
        auth = _json(port, "/nacos/v3/auth/user/login",
                     {"username": nacos["username"], "password": nacos["password"]})
        token = auth.get("data", auth)["accessToken"]
        if not isinstance(token, str) or not token:
            return False
        for domain, expected in members.items():
            interface = "providers:io.cloudweave.domain.v1." + INTERFACES[domain] + "::"
            query = urlencode({"serviceName": interface, "groupName": "DEFAULT_GROUP"})
            rows = _json(port, "/nacos/v3/client/ns/instance/list?" + query, token=token)["data"]
            if isinstance(rows, dict):
                rows = rows["hosts"]
            active = [row for row in rows if row.get("healthy") is True and row.get("enabled") is True]
            # A lingering foreign provider could receive calls signed for this private rehearsal.
            if any(row["ip"] not in (HOST, "localhost.", "localhost") for row in active):
                return False
            if {row["port"] for row in active} != set(expected):
                return False
        return True
    except (OSError, ValueError, TypeError, KeyError, AttributeError, http.client.HTTPException):
        return False


class Gateway:
    """Nginx master reloads only the ready HTTP upstream list. No retry on the write path."""

    def __init__(self, root, executable, env):
        self.root = root
        self.env = env
        self.command = [str(executable.resolve()), "-p", root.as_posix() + "/", "-c", "conf/nginx.conf"]
        self.routes = root / "conf" / "routes.conf"
        self.render = runpy.run_path(str(EDGE / "generate.py"))["render"]
        self.current = None

    def control(self, *args):
        flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
        result = subprocess.run([*self.command, *args], cwd=self.root, env=self.env, timeout=6,
                                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, creationflags=flags)
        if result.returncode:
            raise RuntimeError("Nginx control command failed")

    def configure(self, upstreams):
        if self.current == upstreams:
            return False
        first = self.current is None
        if first:
            for sub in ("logs", "conf", "temp"):
                (self.root / sub).mkdir()
            # A master is needed for reloads to drain old workers instead of cutting open SSE streams.
            template = (EDGE / "nginx.conf").read_text(encoding="utf-8")
            if template.count("master_process off;") != 1 or "proxy_next_upstream off;" not in template:
                raise ValueError("Unexpected local Nginx template")
            config = template.replace("master_process off;", "master_process on;")
            (self.root / "conf" / "nginx.conf").write_bytes(config.encode("utf-8"))
        pending = self.routes.with_suffix(".new")
        pending.write_bytes(self.render(58901, upstreams).encode("utf-8"))
        pending.replace(self.routes)
        self.control("-t")
        if not first:
            self.control("-s", "reload")
        self.current = upstreams
        return first

    def retire(self, process):
        if process.poll() is not None:
            return
        try:
            self.control("-s", "quit")
            process.wait(timeout=8)
        except (OSError, RuntimeError, subprocess.TimeoutExpired):
            if process.poll() is None:
                self.control("-s", "stop")
                process.wait(timeout=4)
