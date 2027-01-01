"""Deterministic loopback double. No external requests. Test data only."""
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
import time

counts = Counter()
lock = threading.Lock()
observations = []


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/observations":
            with lock:
                return self.reply(dict(items=observations[-80:]))
        self.send_error(404)

    def log_message(self, *args):
        pass

    def reply(self, data, status=200, mime="application/json"):
        raw = (json.dumps(data) if isinstance(data, dict) else data).encode()
        self.send_response(status)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(raw)))
        if status == 429:
            self.send_header("Retry-After", "1")
        self.end_headers()
        try:
            if mime=="text/event-stream":
                first,rest=raw.split(b"data: {broken}")
                self.wfile.write(first)
                self.wfile.flush()
                time.sleep(.45)
                raw=b"data: {broken}"+rest
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def drop_for_test(self, body):
        return False

    def do_POST(self):
        # Drain the bounded request first. Closing a socket with unread chunks can turn the
        # synthetic HTTP 403 into a TCP reset on Windows, which tests the wrong fault branch.
        if self.headers.get("Transfer-Encoding","").lower()=="chunked":
            buf=bytearray()
            while True:
                size=int(self.rfile.readline(64).split(b";")[0],16)
                if not size:
                    self.rfile.readline(64)
                    break
                if size+len(buf)>262144:
                    return self.reply({},413)
                buf.extend(self.rfile.read(size))
                self.rfile.read(2)
        else:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > 262144:
                return self.reply({}, 413)
            buf = self.rfile.read(length)
        if self.headers.get("Authorization") != "Bearer fixture-only":
            return self.reply({}, 403)
        body = json.loads(buf)
        if self.drop_for_test(body):
            self.close_connection = True
            return
        model = body["model"]
        time.sleep(0.025)
        if self.path == "/rerank":
            query, docs = body["input"]["query"], body["input"]["documents"]
            if "OUTAGE" in query:
                return self.reply({}, 503)
            if "DENIED" in query:
                return self.reply({}, 401)
            if "SCOPED" in query and any("HIDDEN_CONTENT" in doc for doc in docs):
                return self.reply({}, 400)
            scores = [dict(index=0 if "INVALID" in query else i,
                           relevance_score=.98 if "PREFERRED" in doc else .17)
                      for i, doc in enumerate(docs)]
            return self.reply(dict(output=dict(results=scores), usage=dict(total_tokens=12)))
        if self.path == "/v1/embeddings":
            text = str(body["input"])
            if "ROUTE_DOWN" in text:
                return self.reply({}, 503)
            if "INDEX_MARK" not in text and any(marker in text for marker in (
                    "S22", "抢修", "计费", "复通", "账单", "恢复网络", "收费", "月租", "断网", "话费", "合成验收", "天气", "降雨", "current_date", "专线", "故障")):
                # Synthetic concept labels. Exercise the actual embedding protocol, not model quality.
                groups = (("抢修", "复通", "恢复网络", "断网", "专线", "故障"),
                          ("计费", "账单", "收费", "月租", "话费"),("current_date",))
                items = body["input"] if isinstance(body["input"], list) else [text]
                vectors = []
                for n, item in enumerate(items):
                    index = next((i for i, words in enumerate(groups) if any(w in item for w in words)), 3)
                    vector = [float(i == index) for i in range(1024)]
                    vectors.append(dict(object="embedding", index=n, embedding=vector))
                total = 2 * len(items)
                return self.reply(dict(object="list", model=model, data=vectors[::-1],
                                       usage=dict(prompt_tokens=total, total_tokens=total)))
            if "INDEX_MARK" not in str(body["input"]):
                return self.reply({}, 503)
            return self.reply(dict(object="list", model=model, data=[dict(object="embedding",
                                   index=0, embedding=[1.0]+[0.0]*1023)],
                                   usage=dict(prompt_tokens=2,total_tokens=2)))
        if self.path != "/v1/chat/completions":
            return self.reply({}, 404)
        prompt = str(body["messages"][-1]["content"])
        with lock:
            counts[model,prompt] += 1
            n = counts[model,prompt]
        if model == "always-down" or model == "once" and n == 1:
            return self.reply({},503)
        if model == "transient" and "FAIL" in prompt:
            return self.reply({},503)
        if model in ("auth","quota"):
            return self.reply({},401 if model=="auth" else 429)
        if "CW_PROBE_SEMANTIC" in str(body["messages"][0]):
            exam = json.loads(prompt)
            if body.get("tools") or set(exam) - {"question", "answer", "contexts", "reference"}:
                return self.reply({}, 400)
            response = dict(relevance=[5, 5, 1], answerRelevance=5, claims=[
                dict(text="东区修复时限为24小时", verdict="SUPPORTED", gold="SUPPORTED",
                     evidence=[dict(index=1, quote="东区修复时限为24小时")], goldQuote="东区修复时限为24小时"),
                dict(text="免收上门费", verdict="SUPPORTED", gold="SUPPORTED",
                     evidence=[dict(index=2, quote="东区免收上门费")], goldQuote="免收上门费")])
            text = json.dumps(response)
            if exam["question"] == "duplicate":
                text = '{"claims":[],"claims":[]}'
            if exam["question"] == "fabricated":
                response["claims"][0]["evidence"][0]["quote"] = "虚构证据"
                text = json.dumps(response)
            return self.reply(dict(id="lab-semantic", model=model, object="chat.completion", created=12345,
                                   choices=[dict(index=0, message=dict(role="assistant", content=text),
                                                 finish_reason="stop")],
                                   usage=dict(prompt_tokens=5, completion_tokens=2, total_tokens=7)))
        if "CW_PROBE_ATTRIBUTION" in str(body["messages"][0]):
            if body.get("tools") or "合成工单" in prompt or "已完结" in prompt or "wo-a" in prompt:
                return self.reply({}, 400)
            text = json.dumps(dict(items=[dict(caseNo=1, metric="task", layer="REVIEW", confidence=.61)]))
            return self.reply(dict(id="lab-attribute", model=model, object="chat.completion", created=12345,
                                   choices=[dict(index=0, message=dict(role="assistant", content=text),
                                                 finish_reason="stop")],
                                   usage=dict(prompt_tokens=5, completion_tokens=2, total_tokens=7)))
        if "CW_EVAL_V2" in str(body["messages"][0]):
            exam = json.loads(prompt)
            if (body.get("tools") or set(exam) != {"question", "answer", "reference", "expected",
                    "forbidden", "shouldAbstain", "rubric"} or set(exam["rubric"]) != {"instruction", "role"}):
                return self.reply({}, 400)
            response = dict(score=5, reason="fixture", instructionFollowing=5,
                            roleConsistency=4, clarity=5, answerRelevance=5)
            if "omit-axis" in exam["question"]:
                response.pop("clarity")
            return self.reply(dict(id="lab-split", model=model, object="chat.completion", created=12345,
                                   choices=[dict(index=0, message=dict(role="assistant", content=json.dumps(response)),
                                                 finish_reason="stop")],
                                   usage=dict(prompt_tokens=5, completion_tokens=2, total_tokens=7)))
        if "CW_EVAL_V1" in str(body["messages"][0]):
            exam = json.loads(prompt)
            if body.get("tools") or set(exam) != {"question", "answer", "reference", "expected",
                                                  "forbidden", "shouldAbstain"}:
                return self.reply({}, 400)
            # Deterministic wire test, not an independent measurement of semantic quality.
            text = "invalid" if "bad-grade" in prompt else json.dumps(dict(score=4, reason="fixture"))
            return self.reply(dict(id="lab-grade", model=model, object="chat.completion", created=12345,
                                   choices=[dict(index=0, message=dict(role="assistant", content=text),
                                                 finish_reason="stop")],
                                   usage=dict(prompt_tokens=5, completion_tokens=2, total_tokens=7)))
        if "CW_QUALITY_V1" in str(body["messages"][0]):
            exam = json.loads(prompt)
            if body.get("tools") or set(exam) != {"questions", "path", "instructions"}:
                return self.reply({}, 400)
            # Intentionally fallible word matching. No label, history or tool result is supplied.
            output = [exam["path"] if "日期" in q or "营业日" in q else "" for q in exam["questions"]]
            text = "invalid" if "异常格式" in prompt else json.dumps(output)
            return self.reply(dict(id="synthetic-grade",model=model,object="chat.completion",created=12345,
                choices=[dict(index=0,message=dict(role="assistant",content=text),finish_reason="stop")],
                usage=dict(prompt_tokens=110,completion_tokens=21,total_tokens=131)))
        if model == "no-tool" and "BOX14" in str(body["messages"]):
            names = [item["function"]["name"] for item in (body.get("tools") or [])]
            if not any(m["role"]=="tool" for m in body["messages"]):
                chosen = next((x for x in names if x.startswith("isolate_")), None)
                if chosen:
                    call = dict(id="box",type="function",function=dict(name=chosen,arguments="{}"))
                    msg = dict(role="assistant",content="",tool_calls=[call])
                    return self.reply(dict(id="isolated",model=model,object="chat.completion",created=12345,
                        choices=[dict(index=0,message=msg,finish_reason="tool_calls")]))
        if model == "no-tool" and "S22" in str(body["messages"]):
            names = [item["function"]["name"] for item in (body.get("tools") or [])]
            chosen = next((n for n in ("delegate_agent","search_tools","biz_joint","current_date") if n in names), None)
            if chosen:
                messages = str(body["messages"])
                args = {}
                if chosen == "search_tools":
                    args = {"query":next((q for q in ("复通","抢修","天气","计费","月租","ROUTE_DOWN") if q in prompt),"复通")}
                if chosen == "biz_joint":
                    args = dict(workOrderId="WO-21",account="C-9",filter=dict(regions=["west","east"]))
                if "ALTER22" in messages:
                    args["account"] = "C-77"
                call = dict(id="call_"+chosen,type="function",function=dict(name=chosen,arguments=json.dumps(args)))
                return self.reply(dict(id="routed",model=model,object="chat.completion",created=12345,
                    choices=[dict(index=0,message=dict(role="assistant",content="",tool_calls=[call]),finish_reason="tool_calls")]))
        if model=="no-tool" and "STUDIO21" in str(body["messages"]):
            names=[item["function"]["name"] for item in (body.get("tools") or [])]
            chosen=next((k for k in names if k in ("load_skill","search_tools","combo_lookup_bundle","biz_ticket","biz_bundle")),None)
            if chosen:
                args=dict(workOrderId="WO-21",page=2)
                if chosen.endswith("bundle"):
                    args["filter"]={"regions":["west"]}
                if "TAMPER" in str(body["messages"]):
                    args["page"]=3
                if chosen=="load_skill":
                    args={}
                if chosen=="search_tools":
                    args={"query":"查询"}
                call=dict(id="call_"+chosen,type="function",function=dict(name=chosen,arguments=json.dumps(args)))
                return self.reply(dict(id="studio",model=model,object="chat.completion",created=12345,
                    choices=[dict(index=0,message=dict(role="assistant",content="",tool_calls=[call]),finish_reason="tool_calls")]))
        if model == "no-tool" and "MCP09" in str(body["messages"]):
            tools = body.get("tools") or []
            names = [item["function"]["name"] for item in tools]
            with lock:
                observations.append(dict(tools=names, schemaBytes=len(json.dumps(tools, ensure_ascii=False).encode()),
                                         hasBody="SKILL_MARK" in str(body["messages"])))
            chosen = next((n for n in names if n in ("load_skill", "search_tools", "lookup_ticket")
                           or n.startswith("desk_")), None)
            if "MCP09_GUESS" in prompt:
                chosen = "desk_lookup_ticket"
            if chosen:
                args = dict(workOrderId="WO-21")
                if chosen == "load_skill":
                    args = {}
                if chosen == "search_tools":
                    args = dict(query="查询")
                call = dict(id="call_"+chosen, type="function", function=dict(name=chosen, arguments=json.dumps(args)))
                msg = dict(role="assistant", content="", tool_calls=[call])
                return self.reply(dict(id="managed", model=model, object="chat.completion", created=12345,
                                       choices=[dict(index=0, message=msg, finish_reason="tool_calls")]))
        if model == "no-tool" and "TICKET_CHECK" in str(body["messages"]):
            if not any(msg["role"] == "tool" for msg in body["messages"]):
                if "lookup_ticket" in str(body.get("tools", [])):
                    obj = "WO-22" if "SWAP" in prompt else "WO-21"
                    call = dict(id="lookup_cw", type="function", function=dict(
                        name="lookup_ticket", arguments=json.dumps(dict(workOrderId=obj))))
                    msg = dict(role="assistant", content="", tool_calls=[call])
                    return self.reply(dict(id="ticket", model=model, object="chat.completion", created=12345,
                                           choices=[dict(index=0, message=msg, finish_reason="tool_calls")]))
        if model == "no-tool" and "POST_TOOL" in str(body["messages"]):
            if any(msg["role"]=="tool" for msg in body["messages"]):
                return self.reply({},503)
            call=dict(id="call_cw",type="function",function=dict(name="current_date",arguments="{}"))
            return self.reply(dict(id="tool",model=model,object="chat.completion",created=12345,
                                   choices=[dict(index=0,message=dict(role="assistant",content="",
                                         tool_calls=[call]),finish_reason="tool_calls")]))
        if model == "no-tool" and "BUDGET_CHECK" in str(body["messages"]):
            count = sum(msg["role"] == "tool" for msg in body["messages"])
            if count < 2:
                name = ["load_skill", "current_date"][count]
                call = dict(id="call_" + str(count), type="function", function=dict(name=name, arguments="{}"))
                message = dict(role="assistant", content="", tool_calls=[call])
                return self.reply(dict(id="tool", model=model, object="chat.completion", created=12345,
                                       choices=[dict(index=0, message=message, finish_reason="tool_calls")]))
        if model == "latency":
            time.sleep(6)
        if model == "broken-stream":
            delta = dict(id="lab", model=model,object="chat.completion.chunk",created=12345,
                         choices=[dict(index=0,delta=dict(role="assistant",content="partial"))])
            # Force at least one externally visible batch before a malformed event.
            wire = ("data: "+json.dumps(delta)+"\n\n")*25+"data: {broken}\n\n"
            return self.reply(wire,200,"text/event-stream")
        answer = "" if model=="blank" else "OK [1]"
        if model == "no-tool" and "TICKET_CHECK_LEARN" in str(body["messages"]):
            witnessed = any(m["role"] == "tool" and "CW_PENDING_375" in str(m)
                            for m in body["messages"])
            answer = ("WO-21 正在处理中，暂未确认恢复时间。回执 CW_PENDING_375。"
                      if witnessed else "工单状态待核实。")
        if "STUDIO21" in str(body["messages"]) and "MALFORMED" not in str(body["messages"]):
            answer=json.dumps(dict(answer="OK [1]"))
        if model == "ok" and "WF13" in prompt:
            # Simulate independent work. A slower first branch must still be presented first.
            if prompt.startswith("WF13:A"):
                time.sleep(.85)
                answer = "LINE-101"
            elif prompt.startswith("WF13:B\n"):
                time.sleep(.55)
                answer = ("LINE-101\n" if "LINE-101" in prompt else "") + "DEVICE-202"
            elif prompt.startswith("WF13:BOTH"):
                answer = "LINE-101 / DEVICE-202"
            elif prompt.startswith("WF13:FINAL"):
                answer = "REVIEWED" if "LINE-101" in prompt and "DEVICE-202" in prompt else "MISSING"
            elif prompt.startswith("WF13:ECHO"):
                answer = prompt.split("\n")[-1]
        if model == "ok" and prompt.startswith("MEMORY_READ"):
            # Return only fixture labels actually visible in the supplied history.
            import re
            history = " ".join(str(m["content"]) for m in body["messages"][:-1])
            answer = ",".join(sorted(set(re.findall(r"CWM[0-9]{3}", history)))) or "NONE"
        if "CW_QUALITY_V1" in str(body["messages"][0]):
            exam = json.loads(prompt)
            if body.get("tools") or set(exam) != {"questions", "path", "instructions"}:
                return self.reply({}, 400)
            # Intentionally fallible word matching. No label, history or tool result is supplied.
            output = [exam["path"] if "日期" in q or "营业日" in q else "" for q in exam["questions"]]
            text = "invalid" if "异常格式" in prompt else json.dumps(output)
            return self.reply(dict(id="synthetic-grade",model=model,object="chat.completion",created=12345,
                choices=[dict(index=0,message=dict(role="assistant",content=text),finish_reason="stop")],
                usage=dict(prompt_tokens=110,completion_tokens=21,total_tokens=131)))
        if model == "no-tool" and "BOX14" in str(body["messages"]) and body["messages"][-1]["role"]=="tool":
            answer = "BOX_CHARS="+str(len(prompt))
        if model == "ok" and prompt == "HISTORY_CHECK":
            answer = "HIT" if "QH73" in str(body["messages"][:-1]) else "MISS"
        return self.reply(dict(id="lab", model=model, object="chat.completion", created=12345,
                          choices=[dict(index=0,message=dict(role="assistant",content=answer),
                                        finish_reason="stop")],
                          usage=dict(prompt_tokens=3,completion_tokens=3,total_tokens=6)))


if __name__=="__main__":
    ThreadingHTTPServer(("127.0.0.1",18194),Handler).serve_forever()
