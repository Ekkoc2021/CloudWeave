"""No business system needed. Only serves synthetic GET responses on loopback."""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Event, Thread
import json
import os
import subprocess
import sys
import time

from smoke import request, ADMIN, OTHER, VIEWER
from production_check import alternate

PATH="/admin/ticket-inquiries"
busy=Event()
release=Event()
calls=[]


class Orders(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        calls.append((self.command,self.path))
        if self.headers.get("Authorization") != "Bearer "+os.environ["CW14_TOKEN"]:
            self.send_error(401)
            return
        ticket=self.path.rsplit("/",1)[-1]
        if ticket=="WO-ABSENT":
            self.send_error(404)
            return
        if ticket=="WO-REDIRECT":
            self.send_response(302)
            self.send_header("Location","/unexpected")
            self.end_headers()
            return
        if ticket=="WO-BUSY":
            busy.set()
            release.wait(3)
        if ticket=="WO-SLOW":
            time.sleep(1.8)
        if ticket=="WO-BAD":
            self.send_error(503)
            return
        data=dict(orderNo="WO-WRONG" if ticket=="WO-DRIFT" else ticket,
                  state="NEW_UNKNOWN" if ticket=="WO-INVALID" else "ACCEPTED",
                  revision=9, customer="sensitive-test-marker")
        body=json.dumps(dict(code="OK", data=data)).encode()
        if ticket=="WO-BIG":
            body+=b" "*8500
        self.send_response(200)
        self.send_header("Content-Type","application/json;charset=UTF-8")
        self.end_headers()
        try:
            self.wfile.write(body)
        except OSError:
            pass

    def write_attempt(self):
        calls.append((self.command,"unexpected"))
        self.send_error(405)

    do_POST=do_DELETE=do_PUT=do_PATCH=write_attempt


def check():
    assert request(PATH)["enabled"] and not request(PATH,token=OTHER)["enabled"]
    request(PATH,token=VIEWER,status=403)
    ok=PATH+"/WO-OPEN"
    request(ok,token=VIEWER,status=403)
    request(ok,token=OTHER,status=404)
    request(PATH+"/WO-UNLISTED",status=404)
    assert not calls
    baseline=request("/admin/dispatches")
    expected=dict(ticket="WO-OPEN",version=9,state="ACCEPTED")
    assert request(ok)==expected
    request(PATH+"/WO-ABSENT",status=404)
    for suffix in ("DRIFT","REDIRECT","BIG","INVALID","SLOW"):
        size=len(calls)
        error=request(PATH+"/WO-"+suffix,status=502)
        assert error["code"]=="INQUIRY_FAILED" and "marker" not in str(error)
        assert len(calls)==size+1
        assert request(ok)==expected
    print("PASS denied before outbound, allowlist, ticket binding, redirect, field projection, size, state, timeout")
    with ThreadPoolExecutor(1) as pool:
        first=pool.submit(request,PATH+"/WO-BUSY")
        try:
            assert busy.wait(4)
            assert request(ok,status=429)["code"]=="INQUIRY_BUSY"
        finally:
            release.set()
        assert first.result()["state"]=="ACCEPTED"
    for _ in range(2):
        request(PATH+"/WO-BAD",status=502)
    previous=len(calls)
    assert alternate(ok,code=503)["code"]=="INQUIRY_OPEN"
    assert len(calls)==previous
    time.sleep(3.3)
    assert alternate(ok)==expected and request(ok)==expected
    assert request("/admin/dispatches")==baseline
    assert all(method=="GET" and path.startswith("/orders/WO-") for method,path in calls)
    print("PASS per-node capacity, circuit via configured endpoint, half-open probe, no dispatch mutation",len(calls),"GETs")


if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",18211),Orders) as server:
        Thread(target=server.serve_forever,daemon=True).start()
        try:
            check()
            if "--ui" in sys.argv:
                subprocess.run(["node",Path(__file__).with_suffix(".cjs")],check=True)
                assert all(method=="GET" for method,_ in calls)
        finally:
            server.shutdown()
