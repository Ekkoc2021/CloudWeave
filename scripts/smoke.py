"""Run against a disposable environment. Creates synthetic resources. Uses live model quota."""
import json
import os
import sys
import urllib.request
import urllib.error
import uuid

BASE = os.getenv("CW_TEST_URL", "http://127.0.0.1:8186")
if not (BASE.startswith("https://") or BASE.startswith("http://127.0.0.1:")):
    raise ValueError("Use HTTPS or a loopback origin")
ADMIN = os.environ["CW_ADMIN_TOKEN"]
OTHER = os.environ["CW_SECOND_TOKEN"]
VIEWER = os.environ["CW_USER_TOKEN"]
TAG = uuid.uuid4().hex[:9]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def request(path, body=None, method=None, token=ADMIN, status=200, **headers):
    req = urllib.request.Request(BASE + path, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + token, **headers})
    try:
        resp = urllib.request.build_opener(NoRedirect).open(req, timeout=110)
    except urllib.error.HTTPError as err:
        resp = err
    with resp:
        content = resp.read().decode()
        if resp.status != status:
            raise AssertionError((path, resp.status, content[:220]))
        if resp.headers.get_content_type() == "text/event-stream":
            return [json.loads(s[6:]) for s in content.splitlines() if s.startswith("data: ")]
        return json.loads(content) if content else None


def publish(key, mode="CHAT", kb=None, tools=None, skill="", input_names=None):
    spec = dict(name="联调助手 "+TAG, description="模拟工单", instructions="按要求简短回复，禁止编造事实。",
                mode=mode, knowledgeBase=kb, topK=3, historyTurns=2, timeoutSeconds=80,
                tools=tools or [], skill=skill, inputNames=input_names or [])
    path = "/admin/agents/" + key
    change = dict(spec=spec, expectedRevision=0)
    request(path, change, "PUT", token=VIEWER, status=403)
    draft = request(path, change, "PUT")
    request(path, change, "PUT", status=409)
    request(path, token=OTHER, status=404)
    return request(path+"/publish", dict(revision=draft["revision"]))


def ask(key, question, conversation=None, token=ADMIN, inputs=None):
    params = dict(message=question, conversationId=conversation, inputs=inputs)
    idem = {"Idempotency-Key": str(uuid.uuid4())}
    path = "/v1/agents/"+key+"/runs"
    record = request(path, params, token=token, status=202, **idem)
    rid = record["runId"]
    assert request(path, params, token=token, status=202, **idem)["runId"] == rid
    path = "/v1/runs/"+rid
    request(path, token=OTHER, status=404)
    seq = request(path+"/events", token=token)
    assert [ev["seq"] for ev in seq] == list(range(1,len(seq)+1))
    assert seq[0]["type"] == "run.started"
    assert seq[-1]["type"] == "run.completed", seq[-1]
    replay = request(path+"/events", token=token, **{"Last-Event-ID":"1"})
    assert replay == seq[1:]
    request(path+"/events", token=token, status=204, **{"Last-Event-ID":str(len(seq))})
    result = request(path, token=token)
    assert result["status"] == "completed" and result["answer"]
    assert "".join(ev["text"] for ev in seq if ev["type"]=="answer.delta") == result["answer"]
    print(key, "OK", len(seq), "events", len(result["citations"]), "citations", flush=True)
    return result


def chat():
    key = "chat-"+TAG
    released = publish(key)
    result = ask(key, "请记住本轮代号 CWT-72，仅回复 CWT-72。")
    assert "CWT-72" in result["answer"] and result["releaseId"] == released["id"]
    next_turn = ask(key, "上一轮的代号是什么？只给代号。",result["conversationId"])
    assert "CWT-72" in next_turn["answer"]
    request("/v1/agents/"+key+"/runs",{"message":"X","project":"line-b"},status=400,
            **{"Idempotency-Key":"denied-123"})
    print("PASS real multi-turn, authorization, revision, idempotency, SSE replay")


if __name__ == "__main__":
    chat()
