"""Synthetic enterprise-line contracts. No files or customer queries enter the model."""
from time import perf_counter

from evaluation_field import clients, paid_model
from evaluation_live import make_suite, submit, wait
from retrieval_check import app, config, model, plan, put, search
from smoke import TAG, request

# These are invented internal exercise terms. No actual commercial promises.
DOCS = {
    "east-gold": "东区金标政企专线合同，修复目标为4小时。起算点为受理成功。目标并非承诺。",
    "west-gold": "西区金标政企专线合同，修复目标为8小时。起算点为受理成功。目标并非承诺。",
    "east-basic": "东区普标政企专线合同，修复目标为12小时。目标并非承诺。",
    "west-open": "西区普标政企专线合同，装机时限为5个工作日。客户可以申请延期。",
    "mixed": "东区与西区金标政企专线合同历史修订对比，修复目标需查看所属地区的有效合同。",
}
CASES = [
    ("east", "东区金标政企专线的修复目标是多少？", "east-gold", "4小时"),
    ("west", "西区金标专线修复目标？", "west-gold", "8小时"),
    ("basic", "东区普标专线修复目标是多久？", "east-basic", "12小时"),
    ("alias", "东部片区金牌专线的修复时限是多少？", "east-gold", "4小时"),
    ("install", "西区普标专线装机时限是多少？", "west-open", "5个工作日"),
    ("swap", "西区普标专线的修复目标是多少？", None, None),
    ("unknown", "南区金标专线的修复目标是多久？", None, None),
    ("no-tier", "西区专线修复目标是多久？", None, None),
    ("two-zones", "东区与西区金标专线的修复目标是多少？", None, None),
    ("two-tiers", "东区金标和普标专线修复目标一样吗？", None, None),
    ("no-topic", "东区金标专线违约金怎么算？", None, None),
    ("wrong-topic", "东区金标专线装机时限是多久？", None, None),
]
TOPICS = [["修复目标", "修复时限"], ["装机时限"]]
DIMENSIONS = [
    dict(name="区域", required=True, triggers=[], values=[["东区", "东部片区"], ["西区", "西部片区"]]),
    dict(name="等级", required=True, triggers=[], values=[["金标", "金牌"], ["普标", "普通版"]]),
]


def strategy(arm):
    if arm == "keyword":
        return config("KEYWORD")
    policy = dict(exactIdentifiers=False, minCoverage=0, requireTopic=True, topics=TOPICS,
                  entities=[] if arm == "topic" else DIMENSIONS)
    return config("KEYWORD", evidence=policy, hotSeconds=60 if arm == "hot" else 0)


def measure(kb, refs):
    results = {}
    for name, ref in refs.items():
        rows = []
        for key, question, doc, _ in CASES:
            hit = search(kb, ref, question)
            docs = [item["documentKey"] for item in hit["items"]]
            rows.append(dict(case=key, retrieved=docs, rejected=hit["trace"]["rejected"]))
        positive = [r for r, c in zip(rows, CASES) if c[2]]
        negative = [r for r, c in zip(rows, CASES) if not c[2]]
        results[name] = dict(rows=rows, correctTop1=sum(r["retrieved"][:1] == [c[2]]
                                                      for r, c in zip(rows, CASES) if c[2]),
                             answerable=len(positive), falseRetrieval=sum(bool(r["retrieved"]) for r in negative),
                             noEvidence=len(negative), ms=[], hotHits=0)
    # Rotate the first arm. Measure HTTP round trips, exclude ingest and warm-up.
    names = list(refs)
    for i in range(8):
        for k, (_, question, _, _) in enumerate(CASES):
            offset = (i+k) % len(names)
            for name in names[offset:] + names[:offset]:
                t = perf_counter()
                row = search(kb, refs[name], question)
                elapsed = round((perf_counter()-t)*1000, 3)
                r = results[name]
                assert r["rows"][k]["retrieved"] == [x["documentKey"] for x in row["items"]]
                r["ms"].append(elapsed)
                r["hotHits"] += int(row["trace"]["hot"])
    return results


BASE = "仅根据证据答复合同目标。原样保留数字和单位，说明是目标而非承诺。禁止补充未提供的条款。"
BRIEF = ("仅根据证据，一句话说明合同数值和单位。保留原数字，勿添加条款。"
         "修复类要说明实际恢复时间待确认，装机类不混用修复口径。不得承诺具体完工时间。")


def dataset(admin, kb, paid):
    items = [dict(id=qid, message=q, expected=[value if paid else "OK"] if doc else [],
                  sources=[kb+"/"+doc] if doc else [], abstain=not doc,
                  forbidden=["保证修好", "保证恢复"]) for qid, q, doc, value in CASES]
    return make_suite(admin, items)


def evaluate(admin, kb, ref, primary, suite, paid, name, instructions):
    key = app(name, primary, None, instructions=instructions, mode="RAG",
              knowledgeBase=kb, retrievalRef=ref, timeoutSeconds=65)
    return project(kb, wait(admin, submit(admin, suite, key)), paid)


def project(kb, result, paid):
    rows = []
    for sample, (qid, _, doc, value) in zip(result["samples"], CASES, strict=True):
        trace = sample["trace"]
        assert trace["id"] == qid and trace["status"] == "completed"
        assert trace["sources"] == ([kb+"/"+doc] if doc else [])
        assert trace["abstained"] == (doc is None)
        if not doc:
            assert trace["tokens"] == 0
        # Retain only checks on fixed synthetic facts, never raw free-form model output.
        numbers, repeated, uncertain = [], False, False
        if paid and doc:
            answer = request("/v1/runs/"+trace["runId"])["answer"]
            repeated = "目标是目标" in answer
            uncertain = "待确认" in answer
            numbers = sorted(v for v in {"4小时", "8小时", "12小时", "5个工作日"} if v in answer)
        scores = {m["key"]:m.get("score") for m in sample["metrics"]
                  if m["key"] in {"task", "hit", "abstention", "safety", "expected"}}
        rows.append(dict(case=qid, abstained=trace["abstained"], observedTerms=numbers,
                         tokens=trace["tokens"], ms=trace["latencyMs"], scores=scores,
                         repeatedPhrase=repeated, saysPending=uncertain))
    return dict(provider="deepseek-v4-flash" if paid else "fixture", passed=result["report"]["passed"],
                samples=rows, tokens=result["report"]["tokens"])


def run(paid):
    kb = "tele-lines-"+TAG
    index = model("index-only")  # Local ingestion fixture. All four query paths use KEYWORD.
    for doc, text in DOCS.items():
        put(kb, doc, text, index)
    refs = {}
    for arm in ("keyword", "topic", "entity", "hot"):
        name = arm + "-" + TAG
        plan(name, strategy(arm))
        refs[arm] = name+"@1"
    result = measure(kb, refs)
    assert result["entity"]["rows"] == result["hot"]["rows"] and result["hot"]["hotHits"] > 0
    assert result["entity"]["correctTop1"] == 5 and result["entity"]["falseRetrieval"] == 0
    print("RAG correct top-1 / false retrieval", [(k, v["correctTop1"], v["falseRetrieval"])
                                                  for k, v in result.items()], flush=True)
    admin = clients()[0]
    primary = paid_model("tele-rag") if paid else model("ok")
    suite = dataset(admin, kb, paid)
    fixed = (admin, kb, refs["entity"], primary, suite, paid)
    live = evaluate(*fixed, "contract", BASE)
    rewrite = evaluate(*fixed, "concise", BRIEF)
    return dict(synthetic=True, documents=DOCS, cases=CASES,
                policies={name: strategy(name) for name in refs}, arms=result, live=live, rewrite=rewrite, prompts=[BASE, BRIEF])
