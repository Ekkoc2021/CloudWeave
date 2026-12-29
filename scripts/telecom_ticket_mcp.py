"""Read-only MCP for three synthetic circuit incidents. No upstream connections."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac
import json
import os
import threading

TICKETS = {
    "WO-2026-001": "滨江园区，09:00 受理，P1，全阻且无备路。09:08 网络支撑组已定位跨域光路中断，正在两端测光，尚未恢复。",
    "WO-2026-002": "临港仓储，10:10 受理，P2，主链路丢包。10:18 备路已承载业务，接入维护组排查误码，尚未切回。",
    "WO-2026-003": "科创中心，13:00 受理，13:40 双向连通已恢复，处于恢复观察期，客户尚未确认，未结单。",
}
TOOL = dict(name="lookup_ticket", description="只读查询合成专线工单的进度及处理组",
            annotations=dict(readOnlyHint=True, destructiveHint=False),
            inputSchema=dict(type="object", additionalProperties=False,
                             properties=dict(workOrderId=dict(type="string")), required=["workOrderId"]))


class TicketHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # No ticket identifiers or credentials in logs.

    def reply(self, status, obj=None):
        body = b"" if obj is None else json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            with self.server.lock:
                count = self.server.calls
            return self.reply(200, {"service": "synthetic-line", "calls": count})
        self.reply(405)

    def do_POST(self):
        if self.path != "/mcp":
            return self.reply(404)
        if not hmac.compare_digest(self.headers.get("Authorization", "").encode(), self.server.auth):
            return self.reply(401)
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 16384:
                return self.reply(413)
            req = json.loads(self.rfile.read(size))
            if not isinstance(req, dict) or req.get("jsonrpc") != "2.0":
                return self.reply(400)
            params = req.get("params") or {}
            if not isinstance(params, dict):
                return self.reply(400)
        except (ValueError, RecursionError):
            return self.reply(400)
        method = req.get("method")
        envelope = dict(jsonrpc="2.0", id=req.get("id"))
        if method == "initialize":
            result = dict(protocolVersion=params.get("protocolVersion"), capabilities={"tools": {}},
                          serverInfo=dict(name="synthetic-line", version="1.0"))
        elif method == "notifications/initialized":
            return self.reply(202)
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = dict(tools=[TOOL])
        elif method == "tools/call":
            args = params.get("arguments")
            if (params.get("name") != TOOL["name"] or not isinstance(args, dict)
                    or set(args) != {"workOrderId"} or not isinstance(args["workOrderId"], str)):
                return self.reply(200, dict(envelope, error=dict(code=-32602, message="Invalid tool or arguments")))
            key = args["workOrderId"]
            with self.server.lock:
                self.server.calls += 1
                receipt = self.server.calls
            line = f"{key} {TICKETS[key]}" if key in TICKETS else "未找到该演练工单，不得推测状态。"
            result = dict(content=[dict(type="text", text=f"合成工单 · 回执 LAB-{receipt:05d} · {line}")],
                          isError=False)
        else:
            return self.reply(200, dict(envelope, error=dict(code=-32601, message="Method not found")))
        self.reply(200, dict(envelope, result=result))


def server(token, port=18293):
    if len(token) < 32 or not token.isascii():
        raise ValueError("Set a private preview-only token")
    srv = ThreadingHTTPServer(("127.0.0.1", port), TicketHandler)
    srv.auth = ("Bearer " + token).encode()
    srv.calls = 0
    srv.lock = threading.Lock()
    return srv


if __name__ == "__main__":
    with server(os.environ["CW_LAB_MCP"]) as app:
        app.serve_forever()
