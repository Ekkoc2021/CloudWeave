"""Single-project reference implementation of the CloudWeave work-order port.

Run as a separate process on loopback. A production system must supply the same
object/version/receipt guarantees with its own ACLs, HTTPS and change controls.
"""
import argparse
import hmac
import json
import os
import re
import sqlite3
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import UUID


class Conflict(Exception):
    pass


class Orders:
    def __init__(self, file):
        self.file = file
        with closing(self.connect()) as db:
            db.executescript("""
                pragma journal_mode=WAL;
                create table if not exists ticket(
                    code text primary key, version integer not null,
                    state text not null check(state in ('OPEN','DISPATCHED','ACCEPTED')),
                    assignment text unique);
                create table if not exists action(
                    id text primary key, ticket text not null, version integer not null,
                    status text not null, created_at text default current_timestamp);
                create table if not exists journal(
                    id text not null, operation text not null, outcome text not null,
                    created_at text default current_timestamp, primary key(id,operation));
            """)

    def connect(self):
        db = sqlite3.connect(self.file, timeout=1.5)
        db.execute("pragma synchronous=FULL")
        db.row_factory = sqlite3.Row
        return db

    def seed(self, ticket, version):
        with closing(self.connect()) as db, db:
            db.execute("insert into ticket(code,version,state) values(?,?,'OPEN')",(ticket,version))

    def accept(self, ticket, version):
        """Represent the downstream business step after which undo would be unsafe."""
        with closing(self.connect()) as db, db:
            changed = db.execute("""update ticket set state='ACCEPTED',version=version+1
                where code=? and version=? and state='DISPATCHED'""",(ticket,version))
            if changed.rowcount != 1:
                raise Conflict()

    @staticmethod
    def receipt(db, action):
        row = db.execute("select id,ticket,version,status from action where id=?", (action,)).fetchone()
        return dict(row) if row else None

    def get(self, action):
        with closing(self.connect()) as db:
            return self.receipt(db, action)

    def perform(self, action, code, expected, undo):
        # The business write, action and journal entry share one durable commit.
        with closing(self.connect()) as db, db:
            db.execute("begin immediate")
            prior = self.receipt(db, action)
            if prior and (prior["ticket"],prior["version"]) != (code,expected):
                raise Conflict()
            if undo:
                if prior is None:
                    raise Conflict()
                if prior["status"] != "APPLIED":
                    return prior
                updated = db.execute("""update ticket set state='OPEN',version=version+1,assignment=null
                    where code=? and version=? and assignment=? and state='DISPATCHED'""",
                    (code, expected+1, action))
                outcome = "COMPENSATED" if updated.rowcount else "UNDO_REJECTED"
                db.execute("update action set status=? where id=?", (outcome,action))
            else:
                if prior:
                    return prior
                updated = db.execute("""update ticket set state='DISPATCHED',version=version+1,assignment=?
                    where code=? and version=? and state='OPEN'""",(action,code,expected))
                outcome = "APPLIED" if updated.rowcount else "REJECTED"
                db.execute("insert into action(id,ticket,version,status) values(?,?,?,?)",
                           (action,code,expected,outcome))
            db.execute("insert into journal(id,operation,outcome) values(?,?,?)",
                       (action,"UNDO" if undo else "DISPATCH",outcome))
            return self.receipt(db, action)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(4)

    def reply(self, status, obj):
        body = json.dumps(obj,separators=(",",":")).encode()
        self.send_response(status)
        self.send_header("Content-Type","application/json")
        self.send_header("Cache-Control","no-store")
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def handle_request(self):
        authorization = self.headers.get_all("Authorization") or []
        if len(authorization)!=1 or not hmac.compare_digest(
                authorization[0].encode(), self.server.authorization):
            return self.reply(401,{})
        match = re.fullmatch(r"/tickets/([a-f0-9-]{36})(/undo)?",self.path)
        if not match:
            return self.reply(404,{})
        action, suffix = match.groups()
        try:
            if action != str(UUID(action)):
                raise ValueError()
            if self.command=="GET":
                if suffix:
                    return self.reply(405,{})
                item = self.server.orders.get(action)
                return self.reply(200 if item else 404,item or {})
            key = action+(":undo" if suffix else "")
            if self.headers.get_all("Idempotency-Key") != [key]:
                return self.reply(409,{})
            sizes = self.headers.get_all("Content-Length") or []
            if len(sizes)!=1 or not 1<=int(sizes[0])<=1024 or "Transfer-Encoding" in self.headers:
                return self.reply(400,{})
            if self.headers.get_content_type()!="application/json":
                return self.reply(415,{})
            body = json.loads(self.rfile.read(int(sizes[0])))
            if not isinstance(body,dict) or set(body)!={"ticket","version"}:
                raise ValueError()
            code, version = body["ticket"],body["version"]
            if (not isinstance(code,str) or not re.fullmatch("WO-[A-Z0-9-]{1,60}",code)
                    or type(version) is not int or not 1<=version<2**63-2):
                raise ValueError()
            receipt = self.server.orders.perform(action,code,version,bool(suffix))
            return self.reply(200,receipt)
        except Conflict:
            return self.reply(409,{})
        except (ValueError,UnicodeError):
            return self.reply(400,{})
        except sqlite3.Error:
            return self.reply(503,{})

    do_GET = handle_request
    do_POST = handle_request


def serve(file, port=18191, handler=Handler):
    token = os.environ["CW_ORDER_TOKEN"]
    if not re.fullmatch("[A-Za-z0-9._~-]{32,192}",token):
        raise ValueError("Invalid order token")
    with ThreadingHTTPServer(("127.0.0.1",port),handler) as server:
        server.orders = Orders(file)
        server.authorization = ("Bearer "+token).encode()
        server.serve_forever()


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--database",type=Path,required=True)
    parser.add_argument("--port",type=int,default=18191)
    args=parser.parse_args()
    serve(args.database,args.port)
