"""Loopback test double for an approved, read-only, single-parameter MCP service."""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
import json


class Handler(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def do_GET(self):
        # This fixture does not publish unsolicited server events.
        self.send_response(405)
        self.send_header("Allow","POST")
        self.end_headers()

    def do_POST(self):
        data=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        method=data["method"]
        if method=="initialize":
            result={"protocolVersion":data["params"]["protocolVersion"],
                    "capabilities":{"tools":{"listChanged":False}},
                    "serverInfo":{"name":"cloudweave-test","version":"1.0"}}
        elif method=="tools/list":
            result={"tools":[{"name":"lookup_ticket","description":"查询合成工单",
                    "annotations":{"readOnlyHint":True,"destructiveHint":False},
                    "inputSchema":{"type":"object","properties":{"workOrderId":{"type":"string"}},
                                   "required":["workOrderId"],"additionalProperties":False}}]}
        elif method=="tools/call":
            assert data["params"]["name"]=="lookup_ticket"
            assert data["params"]["arguments"]=={"workOrderId":"WO-21"}
            result={"content":[{"type":"text","text":"模拟处理状态 CW_PENDING_375"}],"isError":False}
        else:
            self.send_response(202)
            self.end_headers()
            return
        content=json.dumps({"jsonrpc":"2.0","result":result,"id":data["id"]}).encode()
        self.send_response(200)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(content)))
        self.end_headers()
        self.wfile.write(content)


if __name__=="__main__":
    ThreadingHTTPServer(("127.0.0.1", 18193),Handler).serve_forever()
