"""Synthetic telecom retrieval benchmark. Requires disposable projects and live model quota.
Predeclared labels, thresholds and generation subset. Export contains no authorizations or run IDs.
"""
import argparse
import json
import math
from pathlib import Path
from statistics import median, mean
from time import perf_counter

from access_check import ADMIN, OTHER, TAG, request, start
from retrieval_check import config, plan, search, put

MODES = ["KEYWORD", "VECTOR", "HYBRID", "RERANK"]
KB = "telecom-"+TAG
# Each question has zero, one or two relevant documents. Codes are checked only on generation.
LINES = [
    ("line-a", ADMIN, {
        "a1": "接入维护。光猫 LOS 红灯闪烁表示收光异常，派单代码 HG21。禁止恢复出厂。",
        "a2": "接入维护。光猫电源灯熄灭时先检查供电插座，派单代码 HG22。",
        "a3": "宽带拨号报错 691 为账号认证失败，重置上网密码，派单代码 PW31。",
        "a4": "宽带拨号报错 678 为链路不通，检查网线和端口，派单代码 PW32。",
        "a5": "家庭无线覆盖弱，卧室信号差时建议加装组网节点，派单代码 WF45。",
        "a6": "家庭宽带迁移住址需携带身份证到厅办理，服务单代码 MV60。",
        "a7": "企业专线迁移地址需要单位授权函，服务单代码 MV61。",
        "a8": "家庭宽带停机保号通过营业厅受理，服务单代码 ST92。"
    }, [
        ("宽带拨号报错 691 的派单代码？", ["a3"]),
        ("光猫亮红灯一直闪，报修时填哪个代码？", ["a1"]),
        ("家里搬到新小区，原来的网络怎么带过去？", ["a6"]),
        ("路由器在客厅，睡觉的屋子连不上网怎么办？", ["a5"]),
        ("公司换办公地点要准备哪种证明？", ["a7"]),
        ("光猫不通电的派单代码是什么？", ["a2"]),
        ("宽带拨号报错 678 检查什么？", ["a4"]),
        ("家庭和企业迁移地址各需要什么材料？", ["a6", "a7"]),
        ("宽带包年续费的折扣代码是什么？", []),
        ("胡萝卜蛋糕需要烤多久？", [])
    ], "HG21"),
    ("line-b", OTHER, {
        "b1": "手机卡遗失，临时挂失请拨打客服热线，业务代码 LS81。挂失不会补发卡片。",
        "b2": "手机卡遗失后补卡需机主本人携身份证到自营厅，业务代码 LS82。",
        "b3": "实体 SIM 连续输错 PIN 被锁，需要使用 PUK 解锁，业务代码 UL40。",
        "b4": "出境后收不到短信，请先开通国际漫游并确认网络注册，业务代码 RM10。",
        "b5": "境外移动数据不可用，确认国际数据漫游开关，业务代码 RM11。",
        "b6": "国内手机流量套餐超额限速可购买提速包，业务代码 SP20。",
        "b7": "个人纸质账单寄送地址变更在客户端办理，受理代码 BL71。",
        "b8": "政企电子发票抬头修改须联系客户经理，受理代码 BL72。"
    }, [
        ("SIM 的 PIN 被锁了，如何解锁？", ["b3"]),
        ("手机卡弄丢了，我想马上冻结防止被人用，业务代码是什么？", ["b1"]),
        ("没了原来的号码卡，要重新领一张去哪里？", ["b2"]),
        ("国外无法接收验证码，先检查什么业务？", ["b4"]),
        ("人在国外，上不了网怎么办？", ["b5"]),
        ("本月用量封顶之后网速很慢怎么恢复？", ["b6"]),
        ("政企发票抬头修改找谁？", ["b8"]),
        ("手机卡遗失，挂失和补卡分别怎么办？", ["b1", "b2"]),
        ("国际漫游语音每分钟的资费代码是什么？", []),
        ("法国的首都是哪里？", [])
    ], "LS81")
]


def settings(mode):
    return config(mode, recallK=8, candidateK=6, minSimilarity=.48,
                  headTail=False, summaryChars=0, minRerank=.25 if mode == "RERANK" else 0)


def timed(token, ref, question):
    t = perf_counter()
    page = search(KB, ref, question, token=token)
    ms = round(1000*(perf_counter()-t), 2)
    return dict(rank=[item["documentKey"] for item in page["items"]], ms=ms, trace=page["trace"])


def scores(row):
    rel = row["gold"]
    positions = [i+1 for i, doc in enumerate(row["rank"]) if doc in rel]
    dcg = sum(1/math.log2(1+p) for p in positions)
    ideal = sum(1/math.log2(2+i) for i in range(min(3, len(rel))))
    return [int(1 in positions), len(positions)/len(rel), 1/positions[0] if positions else 0, dcg/ideal]


def summarize(rows):
    positives = [scores(r) for r in rows if r["gold"]]
    negatives = [r for r in rows if not r["gold"]]
    ms = sorted(r["ms"] for r in rows)
    result = {name: round(mean(values), 4) for name, values in
              zip(["top1", "recall3", "mrr3", "ndcg3"], zip(*positives))}
    result.update(n=len(rows), negativeEmpty=sum(not r["rank"] for r in negatives), negatives=len(negatives),
                  p50=round(median(ms), 2), p95=ms[math.ceil(.95*len(ms))-1])
    for name in ["embeddings", "reranks", "rerankTokens"]:
        result[name] = sum(r["trace"][name] for r in rows)
    return result


def generate(token, agent, question, gold, code):
    t = perf_counter()
    run = start(token, agent, question)
    path = "/v1/runs/"+run["runId"]
    request(path+"/events", token=token)
    result = request(path, token=token)
    ms = round(1000*(perf_counter()-t), 2)
    citations = [request("/v1/sources/"+c["sourceId"], token=token)["documentKey"]
                 for c in result.get("citations", [])]
    answer = result.get("answer") or ""
    refused = "没有找到足够" in answer and not citations
    passed = (code in answer and set(citations) == set(gold)) if gold else refused
    return dict(status=result["status"], answer=answer, citations=citations, refused=refused,
                passed=bool(passed and result["status"] == "completed"), ms=ms)


def evaluate(line, token, docs, questions, code, data):
    refs, agents = {}, {}
    for key, text in docs.items():
        put(KB, key, text, token=token)
    for mode in MODES:
        name = "bench-"+mode.lower()+"-"+TAG
        plan(name, settings(mode), token=token)
        ref = name+"@1"
        refs[mode] = ref
        agents[mode] = name
        path = "/admin/agents/"+name
        spec = dict(name=name, description="合成资料评测", mode="RAG", knowledgeBase=KB, topK=3,
                    instructions="简短回答对应代码，行末必须写出引用编号如 [1]。证据不支持问题时只输出 NO_EVIDENCE。",
                    historyTurns=0, timeoutSeconds=80, retrievalRef=ref)
        request(path, dict(expectedRevision=0, spec=spec), "PUT", token=token)
        request(path+"/publish", dict(revision=1), token=token)
        timed(token, ref, questions[0][0])
    print(line, "ready")
    for i, (question, gold) in enumerate(questions):
        for mode in MODES[i % 4:]+MODES[:i % 4]:
            row = dict(line=line, mode=mode, question=question, gold=gold, **timed(token, refs[mode], question))
            assert not row["trace"]["hot"] and not row["trace"]["fallbacks"]
            assert set(row["rank"]) <= docs.keys()
            data["samples"].append(row)
    for mode in MODES:
        rows = [r for r in data["samples"] if r["line"] == line and r["mode"] == mode]
        print(line, mode, summarize(rows))
        for i in [1, 8]:
            question, gold = questions[i]
            check = generate(token, agents[mode], question, gold, code)
            print(line, mode, i, check["status"], "correct", check["passed"])
            data["generation"].append(dict(line=line, mode=mode, question=question, gold=gold,
                                           code=code if gold else None, **check))
    hot = "hot-"+TAG
    plan(hot, {**settings("RERANK"), "hotSeconds": 120}, token=token)
    trials = [timed(token, hot+"@1", questions[0][0]) for _ in range(12)]
    assert all(t["trace"]["hot"] == (i >= 2) for i, t in enumerate(trials))
    assert all(t["rank"] == trials[1]["rank"] for t in trials[2:])
    data["hot"][line] = trials


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    data = dict(settings={m: settings(m) for m in MODES}, documents={line: docs for line, _, docs, *_ in LINES},
                samples=[], generation=[], hot={}, summary={})
    for scope in LINES:
        evaluate(*scope, data)
    for label in ["line-a", "line-b", "all"]:
        rows = [r for r in data["samples"] if label in ("all", r["line"])]
        data["summary"][label] = {m: summarize([r for r in rows if r["mode"] == m]) for m in MODES}
    print("TOTAL", data["summary"]["all"])
    args.output.write_text(json.dumps(data, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")


if __name__ == "__main__":
    main()
