"""Loopback-only deterministic provider and real synthetic MCP. No remote requests."""
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import sys
from threading import Lock, Thread

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from telecom_ticket_mcp import server as mcp_server, TICKETS

COUNTS = Counter()
LOCK = Lock()


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        if self.path == "/counts":
            with LOCK:
                return self.reply(200, dict(COUNTS))
        self.reply(404, {})

    def body(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks = bytearray()
            while True:
                n = int(self.rfile.readline(64).split(b";")[0], 16)
                if not n:
                    self.rfile.readline(64)
                    return json.loads(chunks)
                if n < 0 or len(chunks) + n > 262144:
                    raise ValueError()
                chunks.extend(self.rfile.read(n))
                self.rfile.read(2)
        n = int(self.headers.get("Content-Length", "0"))
        if not 0 < n <= 262144:
            raise ValueError()
        return json.loads(self.rfile.read(n))

    def do_POST(self):
        if self.headers.get("Authorization") != "Bearer synthetic-ticket":
            return self.reply(403, {})
        try:
            body = self.body()
            model = body["model"]
            if self.path == "/v1/embeddings" and model == "ticket-vector":
                items = body["input"] if isinstance(body["input"], list) else [body["input"]]
                vectors = []
                for i, text in enumerate(items):
                    # Three concept coordinates suffice to test the protocol and rerouting.
                    axis = 1 if "备路已承载" in text else 2 if "恢复观察" in text else 0
                    vector = [float(j == axis) for j in range(1024)]
                    vectors.append(dict(object="embedding", index=i, embedding=vector))
                with LOCK:
                    COUNTS["vectors"] += len(vectors)
                usage = dict(prompt_tokens=len(items), total_tokens=len(items))
                return self.reply(200, dict(model=model, object="list", data=vectors, usage=usage))
            if self.path != "/v1/chat/completions" or model != "ticket-lab" or body.get("stream"):
                return self.reply(400, {})
            msg, finish, metric = decide(body)
            with LOCK:
                COUNTS[metric] += 1
            choice = dict(index=0, message=msg, finish_reason=finish)
            return self.reply(200, dict(id="tel-lab", object="chat.completion", model=model, created=1,
                                        choices=[choice], usage=dict(prompt_tokens=10, completion_tokens=6,
                                                                     total_tokens=16)))
        except (ValueError, KeyError, IndexError, TypeError):
            with LOCK:
                COUNTS["invalid"] += 1
            self.reply(400, {})


def decide(body):
    """Require both real retrieved evidence and a real MCP receipt for the final answer."""
    messages = body["messages"]
    question = "\n".join(str(m["content"]) for m in messages if m["role"] in ("user", "system"))
    selected = set(re.findall(r'WO-2026-00[123]', question))
    if not selected and "演练制度" not in question:
        return dict(role="assistant", content="合成演练，请核实专线编号和故障起始时间。"), "stop", "demo"
    if len(selected) != 1:
        raise ValueError()
    key = selected.pop()
    observed = [m["content"] for m in messages if m["role"] == "tool"]
    if not observed:
        tool = "telco_lookup_ticket"
        if tool not in [t["function"]["name"] for t in body.get("tools", [])]:
            raise ValueError()
        call = dict(id="read_ticket", type="function",
                    function=dict(name=tool, arguments=json.dumps(dict(workOrderId=key))))
        return dict(role="assistant", content="", tool_calls=[call]), "tool_calls", "decisions"
    if len(observed) != 1 or TICKETS[key] not in observed[0] or key not in observed[0]:
        raise ValueError()
    receipt = re.search(r'LAB-\d{5}', observed[0])
    marker = {"WO-2026-001":"首次通报时限为受理后 15 分钟",
              "WO-2026-002":"首次通报时限为受理后 30 分钟",
              "WO-2026-003":"观察完成且客户确认后方可申请结单"}[key]
    citation = re.search(r'(\[\d+\]) [^\n]*' + re.escape(marker), question)
    if not receipt or not citation:
        raise ValueError()
    answer = f"合成演练 {key} · 回执 {receipt[0]}\n{TICKETS[key]}\n手册依据：{marker} {citation[1]}"
    return dict(role="assistant", content=answer), "stop", "grounded"


if __name__ == "__main__":
    token = os.environ["CW_LAB_MCP"]
    with mcp_server(token, 58982) as mcp, ThreadingHTTPServer(("127.0.0.1", 58981), Provider) as provider:
        Thread(target=mcp.serve_forever, daemon=True).start()
        print("Loopback provider and ticket MCP ready", flush=True)
        try:
            provider.serve_forever()
        finally:
            mcp.shutdown()
