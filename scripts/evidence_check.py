"""Exercise the production retrieval path with synthetic loopback embedding/rerank fixtures."""
import json
from urllib.request import Request, urlopen

from access_check import ADMIN, finish, start
from retrieval_check import config, plan, search, put, TAG, app, model, policy, request
from smoke import BASE

TERMS = [["语音", "通话"], ["资费", "收费"]]


def main():
    kb = "evid-" + TAG
    embedding = model("index-only")
    put(kb, "ok", "INDEX_MARK 支持 X7 国际通话收费，每分钟 2 元。", embedding)
    put(kb, "adjacent", "INDEX_MARK X70 国际语音开通需要证件。", embedding)
    put(kb, "wrong", "INDEX_MARK X7 漫游流量资费。", embedding)
    gate = dict(exactIdentifiers=True, minCoverage=0, topics=TERMS, requireTopic=True)
    for bad in (dict(topics=[]), dict(minCoverage=1.1), dict(topics=[["语音", "语音"]]),
                dict(topics=[["通话", " "]])):
        plan(kb, config(evidence={**gate, **bad}), status=400)

    for mode in ("KEYWORD", "VECTOR", "HYBRID", "RERANK"):
        ident = mode.lower() + "-" + TAG
        plan(ident, config(mode, hotSeconds=120, evidence=gate, rerankFallback=mode == "RERANK"))
        ref = ident + "@1"
        for i in range(3):
            page = search(kb, ref, "INDEX_MARK X7 国际语音资费")
            assert [r["documentKey"] for r in page["items"]] == ["ok"], mode
            assert page["trace"]["hot"] == (i == 2)
        for query in ["X70 语音资费", "X777 语音资费", "X7 漫游"]:
            page = search(kb, ref, "INDEX_MARK "+query)
            trace = page["trace"]
            assert not page["items"] and sum(trace["rejected"].values()) == trace["recalled"] > 0
            assert trace["reranks"] == 0 and not trace["hot"]
    page = search(kb, ref, "INDEX_MARK OUTAGE X7 语音资费")
    assert [r["documentKey"] for r in page["items"]] == ["ok"]
    assert page["trace"]["fallbacks"] == ["RRF_ONLY"]

    chat = model("ok")
    agent = app("gated", chat, policy("safe", keywordFallback=True),
                mode="RAG", knowledgeBase=kb, retrievalRef=ref)
    for question in ("INDEX_MARK X70 语音资费", "X777 语音资费"):
        result = finish(ADMIN, start(ADMIN, agent, question))
        assert not result["citations"] and "没有找到足够" in result["answer"]
        path = "/v1/runs/"+result["runId"]
        attempts = request("/admin/policies/attempts?runId="+result["runId"])
        assert not any(r["outcome"] == "OK" for r in attempts)
        if "INDEX_MARK" not in question:
            assert any(r["outcome"] == "KEYWORD_ONLY" for r in attempts)
        headers = {"Authorization": "Bearer " + ADMIN}
        with urlopen(Request(BASE+path+"/events", headers=headers), timeout=15) as response:
            assert response.headers.get("X-CW-Replay") == "inline"
            lines = response.read().splitlines()
        ids = [int(line[4:]) for line in lines if line.startswith(b"id: ")]
        final = [json.loads(line[6:])["type"] for line in lines if line.startswith(b"data: ")]
        assert ids == list(range(1, len(final)+1)) and final[-1] == "run.completed"
        request(path+"/events", status=204, **{"Last-Event-ID": str(ids[-1])})
        tail = request(path+"/events", **{"Last-Event-ID": str(ids[-2])})
        assert [r["type"] for r in tail] == ["run.completed"]
    print("PASS 4 recall modes, hot hits, mixed intent, code mismatch, score before fallback, no chat, inline replay and 204")


if __name__ == "__main__":
    main()
