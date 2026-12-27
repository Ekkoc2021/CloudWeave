"""Synthetic CPU-only retrieval replay using the production Java evidence policy. No remote I/O."""
import argparse
import json

from blind.offline import rank
from evidence_eval import DATA, FIELDS, TOPICS, corpus, evaluate, replay

# Previous failures informed these two groups. They are not independent validation questions.
EXTRA = [["联系人", "经理", "客服"], ["赠送", "转赠"]]
BASE = TOPICS[:7] + FIELDS
PROFILES = {
    "OFF": None,
    "FIELDS": [True, 0, False, BASE],
    "BOUND": [True, 0, False, BASE],
    "FACTS": [True, 0, False, BASE + EXTRA],
    "STRICT": [True, 0, False, BASE + EXTRA],
}
STORE = dict(name="营业点", required=False, triggers=["门店", "营业厅"],
             values=[["北城", "北区店"], ["西城", "西区店"], ["东港", "东区厅"], ["江畔", "滨江店"]])
PLAN = dict(name="套餐", required=False, triggers=["套餐"],
            values=[["云行卡", "云行版"], ["云游卡", "云游版"], ["远航卡", "远航版"]])
DIMENSIONS = {
    "BOUND": [STORE, PLAN],
    "FACTS": [STORE, PLAN],
    "STRICT": [dict(STORE, required=True, triggers=[]), PLAN],
}

# New, separately reported examples. Include both unknowns and answerable comparisons.
CHALLENGE = {
    "stores": ({
        "s1": "东港门店营业时间为九点至十七点。可为云行卡办理换卡。",
        "s2": "江畔门店仅办理挂失，领卡需要预约。",
        "s3": "北城营业厅可受理云游卡退款，三个工作日内到账。",
        "s4": "西城门店的云游卡可办理换卡。退款需到北城营业厅。",
        "s5": "江畔门店周六营业，东港门店周日营业。",
        "s6": "线上办理宽带复机需机主本人验证。",
    }, [
        ("东区厅门店营业时间？", ["s1"]),
        ("滨江店能办理挂失吗？", ["s2"]),
        ("北区店云游版退款多久到账？", ["s3"]),
        ("东港门店云行卡是否能换卡？", ["s1"]),
        ("线上宽带复机需要本人验证吗？", ["s6"]),
        ("江畔和东港门店分别哪天营业？", ["s5"]),
        ("江畔门店营业时间？", []),
        ("江畔门店云游卡退款多久到账？", []),
        ("东港门店云游卡可以换卡吗？", []),
        ("南山门店营业时间？", []),
        ("北城门店的云行卡退款多久到账？", []),
        ("东港门店有没有无障碍通道？", []),
        ("江畔门店和北城营业厅的联系电话？", []),
        ("西城门店营业时间？", []),
    ]),
    "products": ({
        "p1": "云行卡套餐境外通话收费为每分钟两元，国内可免费接听。",
        "p2": "云游卡套餐仅说明境外短信服务。",
        "p3": "远航卡套餐开通后次月生效，支持转赠一次。",
        "p4": "云行卡和云游卡的补卡都须携带身份证。",
        "p5": "宽带移机在客户端预约。",
        "p6": "远航卡在东港门店可以办理挂失。",
    }, [
        ("云行版套餐境外语音资费？", ["p1"]),
        ("云游版套餐是否支持境外短信？", ["p2"]),
        ("远航版套餐何时生效？", ["p3"]),
        ("远航卡能赠送几次？", ["p3"]),
        ("东区厅能为远航版办理挂失吗？", ["p6"]),
        ("宽带如何预约移机？", ["p5"]),
        ("云行卡和云游卡补卡都需要什么？", ["p4"]),
        ("云游版套餐境外通话收费是多少？", []),
        ("云行卡套餐能否转赠？", []),
        ("飞鸟卡套餐开通何时生效？", []),
        ("云游卡套餐开通何时生效？", []),
        ("远航卡套餐在西城门店可以挂失吗？", []),
        ("云行卡套餐境外通话怎么开发票？", []),
        ("远航卡套餐赠送是否要求同一城市？", []),
        ("境外短信能在深海使用吗？", []),
    ]),
}


def samples():
    # All archived rankings are kept as originally observed, including empty lists.
    cases = corpus()
    for line, (docs, items) in CHALLENGE.items():
        for question, gold in items:
            for mode, candidates in rank(question, docs, 2).items():
                cases.append(dict(source="challenge", mode=mode, line=line, documents=docs,
                                  question=question, gold=gold, candidates=candidates))
    return cases


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--record", action="store_true")
    args = parser.parse_args()
    cases = samples()
    timing = replay(cases, PROFILES, DIMENSIONS)
    result = dict(synthetic=True, profiles=PROFILES, dimensions=DIMENSIONS, cases=cases,
                  metrics=evaluate(cases))
    target = DATA / "20-entities.json"
    if args.record:
        target.write_text(json.dumps({**result, "timing": timing}, ensure_ascii=False,
                                     separators=(",", ":"))+"\n", "utf8")
    else:
        prior = json.loads(target.read_text("utf8"))
        prior.pop("timing")
        if result != prior:
            raise SystemExit("Entity replay differs from recorded rankings")
    for test in ("history/VECTOR", "history/HYBRID", "new/BM25", "transfer/BM25", "challenge/BM25"):
        print(test, {k: (v["recall"], v["falseReturns"]) for k, v in
                     result["metrics"][test]["total"].items()})
    print("p95 batch us/query", {k: t["p95UsPerQuery"] for k, t in timing.items()})


if __name__ == "__main__":
    main()
