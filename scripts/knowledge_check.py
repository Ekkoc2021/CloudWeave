"""Requires a disposable pgvector database, working provider keys and the local MCP fixture."""
from smoke import request, publish, ask, TAG, OTHER, VIEWER
import sys


def evidence():
    key = "manual-" + TAG
    endpoint = "/admin/knowledge-bases/" + key + "/documents/steps"
    body = {"title":"故障处理手册", "text":"模拟规定，青禾宽带工单的升级代号为 QH73。处理人应补齐故障描述。"}
    first = request(endpoint, body, "PUT")
    assert first["revision"] == 1
    query = {"query":"青禾宽带工单的升级代号是什么？","topK":3}
    lookup = "/v1/knowledge-bases/"+key+"/search"
    hits = request(lookup,query)["items"]
    assert "QH73" in hits[0]["excerpt"]
    for caller in (OTHER,VIEWER):
        request(lookup,query,token=caller,status=404)
    app = "rag-"+TAG
    publish(app,"RAG",key)
    answer = ask(app,query["query"])
    assert "QH73" in answer["answer"] and "[1]" in answer["answer"]
    empty = ask(app, 'ZZNOTFOUND923X')
    assert not empty['citations'] and '没有找到足够' in empty['answer']
    source = "/v1/sources/"+answer["citations"][0]["sourceId"]
    assert request(source)["sourceId"] == hits[0]["sourceId"]
    request(source,token=OTHER,status=404)
    body["text"] = body["text"].replace("QH73","QH82")
    assert request(endpoint,body,"PUT")["revision"]==2
    request(source,status=404)
    assert "QH82" in request(lookup,query)["items"][0]["excerpt"]
    print("PASS retrieval, tenant checks, citations, superseded document")


def tools():
    app = "agent-"+TAG
    publish(app,"AGENT",tools=["lookup_ticket"],input_names=["workOrderId"],skill="报告工单状态时保留服务返回的完整英文状态码。")
    answer=ask(app,"先调用 load_skill 读取规范，再调用 lookup_ticket 查询 WO-21，请保留原始状态码。",
               inputs={"workOrderId":"WO-21"})
    assert "CW_PENDING_375" in answer["answer"]
    events = request("/v1/runs/"+answer["runId"]+"/events")
    assert sum(e.get("kind")=="tool" for e in events)==2
    print("PASS real tool decisions and loopback MCP response")


if __name__ == "__main__":
    if "tools" not in sys.argv:
        evidence()
    if "rag" not in sys.argv:
        tools()
