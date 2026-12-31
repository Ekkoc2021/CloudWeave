"""Minimal loopback LDAPv3 fixture. Only simple bind, search, base reread and unbind."""
from collections import Counter
from contextlib import contextmanager
from io import BytesIO
from socketserver import BaseRequestHandler, ThreadingTCPServer
from threading import Thread
import secrets
import ssl
import uuid

HOST = "127.0.0.1"
BASE = "dc=cloudweave,dc=invalid"
READER = "cn=reader," + BASE
PERSON = "uid=directory-user,ou=West,ou=NOC," + BASE


def element(tag, content):
    if isinstance(content, str):
        content = content.encode()
    n = len(content)
    length = bytes([n]) if n < 128 else b"\x82" + n.to_bytes(2, "big")
    return bytes([tag]) + length + content


def field(stream):
    header = stream.read(2)
    if not header:
        raise EOFError
    tag, n = header
    if n & 128:
        if n not in (129, 130, 131, 132):
            raise ValueError("invalid length")
        n = int.from_bytes(stream.read(n & 127), "big")
    if n > 16384:
        raise ValueError("unexpected LDAP message size")
    payload = stream.read(n)
    if len(payload) != n:
        raise EOFError
    return tag, payload


def parts(data):
    stream = BytesIO(data)
    while stream.tell() < len(data):
        yield field(stream)


def string(value):
    return element(4, value)


def result(status):
    return element(10, bytes([status])) + string("") + string("")


def entry(dn, attrs):
    pairs = [element(48, string(k) + element(49, string(v))) for k, v in attrs.items()]
    return string(dn) + element(48, b"".join(pairs))


class Directory:
    def __init__(self, contexts):
        self.contexts = contexts
        self.mode = "valid"
        self.snapshot = "normal"
        self.reader = secrets.token_hex(24)
        self.password = secrets.token_hex(24)
        self.ident = str(uuid.uuid4())
        self.events = Counter()
        self.errors = []

    def bind(self, data):
        version, name, password = list(parts(data))
        assert version == (2, b"\x03") and name[0] == 4 and password[0] == 128
        if name[1].decode() == READER and secrets.compare_digest(self.reader.encode(), password[1]):
            return "reader"
        if name[1].decode() == PERSON and secrets.compare_digest(self.password.encode(), password[1]):
            return "user"
        return "invalid"

    def search(self, role, data):
        base, scope, _, limit, _, _, query, attributes = list(parts(data))
        fields = {val.decode().lower() for _, val in parts(attributes[1])}
        if role == "user":
            assert base[1].decode() == PERSON and scope[1] == b"\0" and fields == {"entryuuid"}
            self.events["verify-uuid"] += 1
            identity = str(uuid.uuid4()) if self.snapshot == "reassigned" else self.ident
            return [entry(PERSON, {"entryUUID": identity})]
        assert role == "reader" and base[1].decode() == BASE and scope[1] == b"\x02"
        assert fields == {"uid", "entryuuid", "displayname"} and query[0] == 160
        conditions = list(parts(query[1]))
        assert len(conditions) == 2
        assert list(parts(conditions[0][1])) == [(4, b"objectClass"), (4, b"person")]
        uid = conditions[1]
        if uid == (135, b"uid"):
            assert int.from_bytes(limit[1], "big") == 3
            self.events["sync-search"] += 1
        else:
            assert uid[0] == 163 and int.from_bytes(limit[1], "big") == 2
            key, value = list(parts(uid[1]))
            assert key == (4, b"uid") and value[0] == 4
            self.events["login-search"] += 1
            if value[1] != b"directory-user":
                return []
        title = "目录值班员" if self.snapshot != "updated" else "目录调度员"
        rows = [entry(PERSON, {"uid": "directory-user", "entryUUID": self.ident, "displayName": title})]
        if self.snapshot == "duplicate":
            rows.append(entry("uid=duplicate," + BASE, {"uid": "duplicate", "entryUUID": self.ident}))
        if self.snapshot == "collision":
            rows.append(entry("uid=local-root," + BASE, {"uid": "local-root", "entryUUID": str(uuid.uuid4())}))
        return rows


class Handler(BaseRequestHandler):
    def handle(self):
        d = self.server.directory
        self.request.settimeout(6)
        try:
            mode = d.mode
            with d.contexts[mode].wrap_socket(self.request, server_side=True) as tls:
                d.events["tls-" + mode] += 1
                with tls.makefile("rb") as stream:
                    self.serve(d, tls, stream)
        except (EOFError, ConnectionError, ssl.SSLError):
            return
        except Exception as exc:
            d.errors.append((type(exc).__name__, exc.__traceback__.tb_next.tb_lineno
                             if exc.__traceback__.tb_next else 0))

    def serve(self, d, tls, stream):
        role = None
        for _ in range(6):
            tag, body = field(stream)
            assert tag == 48
            mid, operation, *_ = list(parts(body))
            assert mid[0] == 2
            def send(code, value):
                tls.sendall(element(48, element(2, mid[1]) + element(code, value)))
            opcode, data = operation
            if opcode == 66:
                return
            if opcode == 96:
                role = d.bind(data)
                d.events["bind-" + role] += 1
                send(97, result(49 if role == "invalid" else 0))
            elif opcode == 99 and role in {"reader", "user"}:
                for record in d.search(role, data):
                    send(100, record)
                send(101, result(0))
            else:
                raise ValueError("unsupported fixture operation")


@contextmanager
def listen(directory):
    with ThreadingTCPServer((HOST, 0), Handler) as server:
        server.directory = directory
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_address[1]
        finally:
            server.shutdown()
            thread.join()
