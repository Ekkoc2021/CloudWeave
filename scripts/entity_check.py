"""Fixed synthetic store fixtures. Validate actual authorized recall, degradation and rejection."""
from access_check import ADMIN, TAG, finish, start
from retrieval_check import app, config, model, plan, policy, put, request, search

STORE = dict(name="门店", required=False, triggers=["门店", "营业厅"],
             values=[["北城", "北区店"], ["西城", "西区店"]])
EVIDENCE = dict(entities=[STORE], topics=[["营业时间", "受理时段"]], exactIdentifiers=False,
                requireTopic=False, minCoverage=0)


def main():
    kb = "entity-"+TAG
    embed = model("index-only")
    put(kb, "north", "INDEX_MARK 北区店 流量包申请", embed)
    put(kb, "west", "INDEX_MARK 西城门店营业时间为九点", embed)
    put(kb, "mixed", "INDEX_MARK 北城门店迁移，西城营业时间不变", embed)
    for item in [dict(values=[]), dict(required=True), dict(values=[["R1"], ["Ｒ１"]])]:
        plan(kb, config(evidence=dict(EVIDENCE, entities=[{**STORE, **item}])), status=400)
    for mode in ("KEYWORD", "VECTOR", "HYBRID", "RERANK"):
        key = "store-"+mode.lower()+"-"+TAG
        plan(key, config(mode, evidence=EVIDENCE, hotSeconds=60, rerankFallback=mode=="RERANK"))
        ref = key+"@1"
        for i in range(3):
            hit = search(kb, ref, "INDEX_MARK 西区店营业时间")
            assert [r["documentKey"] for r in hit["items"]] == ["west"]
            assert hit["trace"]["hot"] == (i == 2)
        for q, why in [("北城门店营业时间", "ENTITY_MISMATCH"), ("东城营业厅", "UNKNOWN_ENTITY"),
                       ("北城和西城营业时间", "AMBIGUOUS_ENTITY")]:
            page = search(kb, ref, "INDEX_MARK "+q)
            assert not page["items"] and page["trace"]["rejected"].get(why, 0)>0, (mode, why)
            assert page["trace"]["reranks"] == 0
    hit = search(kb, ref, "INDEX_MARK OUTAGE 西区店营业时间")
    assert [r["documentKey"] for r in hit["items"]] == ["west"]
    assert "RRF_ONLY" in hit["trace"]["fallbacks"]
    agent = app("entity", model("ok"), policy("fallback", keywordFallback=True),
                mode="RAG", knowledgeBase=kb, retrievalRef=ref)
    for q in ("INDEX_MARK 北城门店营业时间", "北城门店营业时间"):
        run = finish(ADMIN, start(ADMIN, agent, q))
        assert "没有找到足够" in run["answer"] and not run["citations"]
        attempts = request("/admin/policies/attempts?runId="+run["runId"])
        assert not any(r["outcome"]=="OK" for r in attempts)
        if "INDEX_MARK" not in q:
            assert any(r["outcome"]=="KEYWORD_ONLY" for r in attempts)
    print("PASS 4 modes, alias, mixed document, unknown entity, cache, both fallbacks, refusal")


if __name__ == "__main__":
    main()
