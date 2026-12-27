"""Fault injection only. Dedicated local instance with Viking URL http://127.0.0.1:18195."""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from threading import Thread
from time import sleep
import json
from memory_check import settings, template, trace, turn, model, policy, app, TAG, request, forget


class Faults(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, data, status=200):
        body=json.dumps(dict(status="ok", result=data)).encode()
        self.send_response(status)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except OSError:
            pass

    def do_POST(self):
        assert self.headers.get("X-API-Key") == "fixture-only"
        data=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.endswith("/sessions"):
            self.server.created+=1
            if self.server.mode=="AUTH":
                return self.reply({},403)
            return self.reply(dict(session_id=data["session_id"],auto_commit_policy={} if self.server.mode=="UNSAFE_CONFIG" else None))
        assert self.path.endswith("/messages/batch")
        self.server.writes+=1
        self.server.messages=data["messages"]
        size=len(self.server.messages)
        return self.reply(dict(session_id=self.path.split("/")[-3],added=size,message_count=size))

    def do_GET(self):
        if self.server.mode=="TIMEOUT":
            sleep(1.4)
        data=[dict(role=x["role"],parts=[dict(type="text",text=x["content"])]) for x in self.server.messages]
        if self.server.mode=="MISMATCH":
            data[0]["parts"][0]["text"]="CWM999"
        return self.reply(dict(messages=data))

    def do_DELETE(self):
        if self.server.mode=="CLEANUP_PENDING":
            return self.reply({},503)
        return self.reply(dict(session_id=self.path.split("/")[-1]))


def check(server):
    server.created=server.writes=0
    name="fault-"+TAG
    template(name,settings("SHADOW",shadowTimeoutMs=850))
    agent=app("memfault",model("ok"),policy("memfault",threshold=2,cooldownSeconds=10),
              memoryRef=name+"@1",historyTurns=3,timeoutSeconds=30)
    for mode in ["MISMATCH","AUTH","CIRCUIT","MATCH","UNSAFE_CONFIG","MATCH","TIMEOUT","MATCH","CLEANUP_PENDING"]:
        server.mode=mode
        if mode=="CIRCUIT":
            count=server.created
        before=server.writes
        first=turn(agent,"目标：CWM728")
        second=turn(agent,"MEMORY_READ",first)
        observed=trace(second)
        assert second["answer"]=="CWM728" and observed["shadow"]==mode,(observed,mode)
        attempts=request("/admin/policies/attempts?runId="+second["runId"])
        assert any(a["outcome"]=="SHADOW_"+mode for a in attempts)
        assert server.writes-before==(0 if mode in ["AUTH","CIRCUIT","UNSAFE_CONFIG"] else 1)
        if mode=="CIRCUIT":
            assert count==server.created
            sleep(10.2)
        receipt=forget(second)
        assert receipt["pendingCleanup"]==(1 if mode in ["TIMEOUT","CLEANUP_PENDING"] else 0),receipt
        print("PASS",mode,"local answer unchanged, single batch at most",observed["shadowMs"])
    server.mode="MATCH"
    for _ in range(42):
        sleep(3.5)
        if not forget(second)["pendingCleanup"]:
            print("PASS deferred deletion acknowledged")
            return
    raise AssertionError("cleanup deadline")


if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",18195),Faults) as server:
        Thread(target=server.serve_forever,daemon=True).start()
        try:
            check(server)
        finally:
            server.shutdown()
