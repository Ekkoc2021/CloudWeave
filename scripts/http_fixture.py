"""Synthetic, loopback only. Check the exact query, projection and request body."""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from threading import Lock
import json

count=0
lock=Lock()

class Fixture(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def reply(self,body,status=200):
        wire=json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(wire)))
        self.end_headers()
        self.wfile.write(wire)

    def do_GET(self):
        global count
        if self.path=="/count":
            return self.reply(count)
        with lock:
            count+=1
        if self.path!="/tickets/WO-21?page=2":
            return self.reply({},400)
        self.reply({"data":{"status":"SYNTHETIC_OK"},"ignored":"PRIVATE_FIXTURE"})

    def do_POST(self):
        global count
        with lock:
            count+=1
        payload=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path == "/joint" and payload == dict(workOrderId="WO-21",account="C-9",filter={"regions":["west","east"]}):
            return self.reply({"data":{"status":"JOINT_OK"},"private":"NEVER_FORWARD"})
        if self.path!="/search" or payload!=dict(workOrderId="WO-21",page=2,filter={"regions":["west"]}):
            return self.reply({},400)
        self.reply({"data":{"status":"SYNTHETIC_OK"},"ignored":"PRIVATE_FIXTURE"})

if __name__=="__main__":
    import os
    port = 18197 if os.getenv("CW_EXTRA_LAB")=="1" else 18196
    ThreadingHTTPServer(("127.0.0.1",port),Fixture).serve_forever()
