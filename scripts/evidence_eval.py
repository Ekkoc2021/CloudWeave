"""Local synthetic replay. Requires a JDK and mvn package. No model, network or enterprise data."""
import argparse
from base64 import b64encode
from collections import defaultdict
import json
from math import ceil
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

from blind.metrics import report
from blind.offline import rank

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "docs/verification"
TOPICS = [["续费", "续签"], ["折扣", "优惠", "打折"], ["语音", "通话"], ["资费", "收费"],
          ["退款", "退费"], ["赔付", "赔偿"], ["装机", "安装"], ["宽带", "固网"],
          ["解锁", "解封"]]
FIELDS = [["到账", "入账"], ["截止", "有效期", "到期"], ["上限", "最多", "限额"],
          ["生效", "启用时间"], ["违约金", "解约费"], ["受理时段", "营业时间"]]
PROFILES = {
    "OFF": None,
    "ID": [True, 0, False, []],
    "COVER": [False, .2, False, []],
    "TOPIC": [True, 0, False, TOPICS[:7]],
    # Post-hoc diagnostic on history/new. Only 'transfer' is new to this rule.
    "FIELDS": [True, 0, False, TOPICS[:7] + FIELDS],
    "STRICT": [True, .2, True, TOPICS],
}
# Independent from the old rankings. Intentionally includes same-topic missing facts.
NEW = {
    "line-a": ({
        "f1": "家庭宽带 X7 续签满一年享九折优惠，营业厅办理。",
        "f2": "家庭宽带 X70 仅可线上续费。",
        "f3": "企业专线预约装机须出示授权书，工单类型 OLT-21。",
        "f4": "家庭宽带移机携带机主身份证，周末可以受理。",
        "f5": "固网宽带投诉核实后可申请退费。",
    }, [
        ("家庭宽带 X7 续费折扣是多少？", "f1"),
        ("家庭宽带 X70 怎么续费？", "f2"),
        ("OLT-21 预约安装需要什么资料？", "f3"),
        ("周末能受理家庭宽带移机吗？", "f4"),
        ("宽带投诉核实后怎么退款？", "f5"),
        ("公司办专线要带什么证明？", "f3"),
        ("家庭宽带 X71 续费折扣？", ""),
        ("家庭宽带 X70 是否有续费折扣？", ""),
        ("OLT-210 专线预约装机找谁？", ""),
        ("家庭宽带移机赔付标准？", ""),
        ("宽带退款多久到账？", ""),
        ("宽带 X7 续费折扣截止日期？", ""),
    ]),
    "line-b": ({
        "m1": "国际漫游 R15 开通后可收短信，验证码需开启网络注册。",
        "m2": "国际漫游 R16 通话收费为每分钟三元。",
        "m3": "手机卡 PIN 被锁，在客户端用 PUK 解封。",
        "m4": "手机停机保号到营业厅办理。",
        "m5": "流量包 M8 误购可在当日申请退款。",
    }, [
        ("R16 国际漫游语音资费？", "m2"),
        ("Ｒ１５ 国际漫游收不到验证码？", "m1"),
        ("手机卡 PIN 如何解锁？", "m3"),
        ("手机停机保号去哪里？", "m4"),
        ("误购 M8 流量包可以退费吗？", "m5"),
        ("短信验证码要开什么？", "m1"),
        ("国际漫游 R15 语音资费？", ""),
        ("R160 国际漫游通话收费？", ""),
        ("手机卡停机赔偿标准？", ""),
        ("流量包 M8 续费优惠？", ""),
        ("手机卡 PIN 解锁次数上限？", ""),
        ("国际漫游 R16 语音资费何时生效？", ""),
    ]),
}


TRANSFER = {
    "line-a": ({
        "s1": "宽带 Y9 退费将在三个工作日内入账。",
        "s2": "家庭宽带 Y7 可以申请退款。",
        "s3": "专线合约 T6 提前解约费为每月二十元。",
        "s4": "专线合约 T5 提前解约需要经理审核。",
    }, [
        ("宽带 Y9 退款何时到账？", "s1"),
        ("专线合约 T6 违约金怎么算？", "s3"),
        ("宽带 Y7 退费多久到账？", ""),
        ("专线合约 T5 违约金多少钱？", ""),
        ("宽带 Y9 退款进度向哪位经理查询？", ""),
    ]),
    "line-b": ({
        "s5": "流量优惠包 P6 有效期至本月底。",
        "s6": "流量优惠包 P7 由门店开通。",
        "s7": "西城门店营业时间为九点至十七点。",
        "s8": "北城门店可办理流量包。",
    }, [
        ("流量优惠包 P6 截止日期？", "s5"),
        ("西城门店受理时段？", "s7"),
        ("流量优惠包 P7 何时到期？", ""),
        ("北城门店营业时间？", ""),
        ("流量优惠包 P6 可否赠送？", ""),
    ]),
}


def corpus():
    history = json.loads((DATA/"10-samples.json").read_text("utf8"))
    cases = []
    for row in history["samples"]:
        cases.append(dict(source="history", line=row["line"], mode=row["mode"],
                          documents=history["documents"][row["line"]], question=row["question"],
                          gold=row["gold"], candidates=row["rank"]))
    for source, line, (docs, items) in (
            (source, line, data) for source, group in [("new", NEW), ("transfer", TRANSFER)]
            for line, data in group.items()):
        for question, answer in items:
            for mode, order in rank(question, docs, 2).items():
                cases.append(dict(source=source, line=line, mode=mode, documents=docs,
                                  question=question, gold=[answer] if answer else [], candidates=order))
    return cases


def replay(cases, profiles=PROFILES, dimensions=None):
    lines = []
    for name, settings in profiles.items():
        ids, minimum, required, groups = settings or (False, 0, False, [])
        lines.append("\t".join([name, str(ids), str(minimum), str(required),
                                *[",".join(group) for group in groups]]))
        for entity in (dimensions or {}).get(name, []):
            lines.append("\t".join(["ENTITY", name, entity["name"], str(entity["required"]),
                                    ",".join(entity["triggers"]),
                                    *[",".join(group) for group in entity["values"]]]))
    lines.append("")
    for c in cases:
        fields = [c["question"], *[c["documents"][k] for k in c["candidates"]]]
        lines.append("\t".join(b64encode(f.encode()).decode() for f in fields))
        c.update(rankings={}, reasons={})
    classes = str(ROOT/"server/target/classes")
    with TemporaryDirectory() as tmp:
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", classes, "-d", tmp,
                        str(ROOT/"scripts/EvidenceReplay.java")], check=True)
        run = subprocess.run(["java", "-cp", os.pathsep.join([tmp, classes]),
                              "io.cloudweave.knowledge.EvidenceReplay"],
                             input="\n".join(lines)+"\n", encoding="utf8", stdout=subprocess.PIPE, check=True)
    output = iter(run.stdout.splitlines())
    for name in profiles:
        for c in cases:
            key, reasons = next(output).split(" ", 1)
            if name != key:
                raise ValueError("profile mismatch")
            result = dict(zip(c["candidates"], reasons.split(",") if reasons else [], strict=True))
            c["reasons"][name] = result
            c["rankings"][name] = [k for k, reason in result.items() if reason == "ACCEPT"][:3]
    timings = defaultdict(list)
    for line in output:
        unit, name, nanos = line.split()
        if unit != "ns":
            raise ValueError("missing batch timing")
        timings[name].append(int(nanos))
    return {key: dict(batchNs=rows, **{
        "p%dUsPerQuery" % q: round(sorted(rows)[ceil(q*len(rows)/100)-1]/1000/len(cases), 3)
        for q in (50, 95)}) for key, rows in timings.items()}


def evaluate(cases):
    scores = {}
    for source, mode in sorted({(c["source"], c["mode"]) for c in cases}):
        group = [c for c in cases if c["mode"] == mode and c["source"] == source]
        labels = {(i, k): 2 if k in c["gold"] else 0
                  for i, c in enumerate(group) for k in c["documents"]}
        scores[source+"/"+mode] = report((group, labels, None))
    return scores


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--record", action="store_true")
    args = parser.parse_args()
    cases = corpus()
    timing = replay(cases)
    result = dict(synthetic=True, profiles=PROFILES, cases=cases, metrics=evaluate(cases))
    dest = DATA/"19-evidence.json"
    if args.record:
        dest.write_text(json.dumps({**result, "timing": timing}, ensure_ascii=False,
                                   separators=(",", ":"))+"\n", "utf8")
    else:
        saved = json.loads(dest.read_text("utf8"))
        saved.pop("timing")
        if saved != result:
            raise SystemExit("rankings or labels changed")
    for mode, table in result["metrics"].items():
        print(mode, {name: (row["recall"], row["falseReturns"]) for name, row in table["total"].items()})
    print("batch p95 us/query", {k: t["p95UsPerQuery"] for k, t in timing.items()})


if __name__ == "__main__":
    main()
