"""Two isolated platform nodes, synthetic model and a disposable real order database."""
import concurrent.futures
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from contextlib import closing, contextmanager
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "integrations/orders"))
from orders import Handler, Orders, serve


class CrashAfterCommit(Handler):
    def reply(self, status, obj):
        if self.command == "POST" and obj.get("status") == "APPLIED":
            os._exit(70)  # Only the disposable child, after the SQLite commit.
        super().reply(status, obj)


def invoke(action, ticket=None, undo=False, auth=True):
    suffix = "/undo" if undo else ""
    body = json.dumps(dict(ticket=ticket, version=7)).encode() if ticket else None
    headers = {"Authorization": "Bearer "+(os.environ["CW14_TOKEN"] if auth else "invalid"),
               "Idempotency-Key": action+(":undo" if undo else ""), "Content-Type":"application/json"}
    req = urllib.request.Request("http://127.0.0.1:18191/tickets/"+action+suffix, body, headers)
    try:
        with urllib.request.urlopen(req, timeout=5) as response:
            return response.status, json.load(response)["status"]
    except urllib.error.HTTPError as error:
        return error.code, None


@contextmanager
def service(file, mode):
    child = subprocess.Popen([sys.executable, __file__, "service", file, mode],
                             env=dict(os.environ, CW_ORDER_TOKEN=os.environ["CW14_TOKEN"]))
    try:
        for _ in range(50):
            assert child.poll() is None, "check test port 18191"
            try:
                if invoke(str(uuid.uuid4()))[0] == 404:
                    break
            except OSError:
                pass
            time.sleep(.1)
        else:
            raise TimeoutError("order service")
        yield child
    finally:
        if child.poll() is None:
            child.terminate()
        child.wait(timeout=5)


def check(file):
    from business_check import (app, model, TAG, MEMBERS, profile, scope, rotate, save,
                                flow, alternate, request, OTHER)
    agent = app("field", model("ok"), None)
    base = "/admin/dispatches"
    db = Orders(file)

    def submit(case):
        ticket = "WO-"+case+"-"+TAG.upper()
        db.seed(ticket, 7)
        path = MEMBERS+"/crew-"+case.lower()+"-"+TAG
        save(path, profile(scope([agent], objects=["dispatch_ticket/"+ticket]), "ADMIN"))
        caller = rotate(path)
        action = dict(kind="DISPATCH_TICKET", target=ticket, version=7)
        graph = flow.publish("field-"+case.lower(), [flow.call("check", agent, next="approve"),
            flow.node("approve", "APPROVAL", review="OWNER", effect=action)])
        execution = flow.wait(flow.start(graph, token=caller)["id"], "APPROVAL", caller)["execution"]
        flow.decision(execution, "APPROVE", "已核对派单目标")
        return execution["id"], ticket, caller

    def observe(fid, state, after=0):
        end = time.monotonic()+30
        while time.monotonic() < end:
            row = next(d for d in alternate(base) if d["flow_id"] == fid)
            if row["state"] == state and row["version"] > after:
                return row
            time.sleep(.2)
        raise AssertionError((state, row["state"]))

    def undo(fid, ticket, caller, accepted):
        row = observe(fid, "APPLIED")
        action = row["id"]
        path = base+"/"+action
        if accepted:
            db.accept(ticket, 8)
        request(path+"/compensate", dict(version=row["version"], reason="重新核实派单范围"), status=204)
        state = "MANUAL" if accepted else "COMPENSATED"
        final = observe(fid, state)
        if accepted:
            request(path+"/verify", dict(version=final["version"], reason="复核接单状态"), status=204)
            observe(fid, state, final["version"])
        history = path+"/decisions"
        request(history, token=caller, status=403)
        assert not request(history, token=OTHER)
        assert len(request(history)) == (2 if accepted else 1)
        assert invoke(action)[1] == ("UNDO_REJECTED" if accepted else "COMPENSATED")
        with closing(db.connect()) as conn:
            info = conn.execute("select state,version from ticket where code=?", (ticket,)).fetchone()
            assert tuple(info) == ("ACCEPTED" if accepted else "OPEN", 9)
            assert conn.execute("select count(*) from journal where id=?", (action,)).fetchone()[0] == 2
        print("PASS durable HTTP", state, info["state"], "v9, two journal entries, owner decisions")

    with service(file, "drop") as child:
        pending = submit("RECOVER")
        assert child.wait(timeout=15) == 70
    with service(file, "normal"):
        undo(*pending, False)
        undo(*submit("ASSIGNED"), True)
        db.seed("WO-CAS", 7)
        action = str(uuid.uuid4())
        assert invoke(action, auth=False)[0] == 401
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            for reverse, result in [(False, "APPLIED"), (True, "COMPENSATED")]:
                assert set(pool.map(lambda _: invoke(action, "WO-CAS", reverse), range(8))) == {(200, result)}
        assert invoke(action, "WO-OTHER")[0] == 409
        assert invoke(str(uuid.uuid4()), "WO-CAS")[1] == "REJECTED"
        print("PASS concurrency 8+8, mismatched key, stale version, unauthorized")


if __name__ == "__main__":
    if sys.argv[1:2] == ["service"]:
        serve(sys.argv[2], handler=CrashAfterCommit if sys.argv[3] == "drop" else Handler)
    else:
        with tempfile.TemporaryDirectory() as tmp:
            check(str(Path(tmp)/"orders.db"))
