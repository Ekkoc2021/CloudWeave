"""Loopback protocol double. Separate legacy and paginated routes, no real credentials."""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from threading import Lock
from time import sleep
import json

lock = Lock()
state = dict(mode="normal", starts=0, lists=0, calls=0, drops=0)


def tool(name, mode):
    if name == "lookup_bundle":
        return dict(name=name,description="受控多参数工单" if mode!="drift" else "changed",
                    annotations=dict(readOnlyHint=True,destructiveHint=False),
                    inputSchema=dict(type="object",additionalProperties=False,required=["workOrderId","page","filter"],
                    properties=dict(workOrderId=dict(type="string"),page=dict(type="integer",minimum=1,maximum=5),
                    filter=dict(type="object",additionalProperties=False,required=["regions"],
                                properties=dict(regions=dict(type="array",items=dict(type="string"),maxItems=3))))))
    write = name == "write_ticket"
    return dict(name=name, description="changed" if mode == "drift" else "查询合成工单",
                annotations=dict(readOnlyHint=not write, destructiveHint=write),
                inputSchema=dict(type="object", properties={"workOrderId": {"type": "string"}},
                                 required=["workOrderId"], additionalProperties=False))


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, body):
        content = json.dumps(body).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def do_GET(self):
        if self.path == "/stats":
            with lock:
                return self.reply(state)
        self.send_response(405)
        self.send_header("Allow", "POST")
        self.end_headers()

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path == "/fixture":
            with lock:
                state.update(mode=data["mode"], starts=0, lists=0, calls=0, drops=0)
                return self.reply(state)
        multi = self.path == "/v2"
        method = data["method"]
        with lock:
            mode = state["mode"] if multi else "normal"
            if method == "initialize":
                state["starts"] += 1
                if mode == "disconnect" and not state["drops"]:
                    state["drops"] += 1
                    self.close_connection = True
                    return
            if method == "tools/list":
                state["lists"] += 1
            if method == "tools/call":
                state["calls"] += 1
        if method == "initialize":
            result = dict(protocolVersion=data["params"]["protocolVersion"],
                          capabilities={"tools": {"listChanged": False}},
                          serverInfo={"name": "cloudweave-test", "version": "1.0"})
        elif method == "tools/list":
            if multi and not (data.get("params") or {}).get("cursor"):
                if mode == "slow":
                    sleep(1.2)
                result = dict(tools=[tool("write_ticket", mode), tool("lookup_1", mode)], nextCursor="page-2")
            elif multi:
                result = dict(tools=[tool("lookup_ticket", mode),tool("lookup_bundle",mode)] +
                              [tool("lookup_"+str(i), mode) for i in range(2, 23)])
                if mode == "cycle":
                    result["nextCursor"] = "page-2"
            else:
                result = dict(tools=[tool("lookup_ticket", mode)])
        elif method == "tools/call":
            assert data["params"]["name"].startswith("lookup_")
            if data["params"]["name"]=="lookup_bundle":
                assert data["params"]["arguments"]==dict(workOrderId="WO-21",page=2,filter={"regions":["west"]})
            else:
                assert data["params"]["arguments"] == {"workOrderId": "WO-21"}
            if mode == "drop-call":
                self.close_connection = True
                return
            answer = "x"*300 if mode == "oversize" else "模拟处理状态 CW_PENDING_375"
            result = dict(content=[dict(type="text", text=answer)], isError=False)
        else:
            self.send_response(202)
            self.end_headers()
            return
        self.reply(dict(jsonrpc="2.0", result=result, id=data["id"]))


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 18193), Handler).serve_forever()
