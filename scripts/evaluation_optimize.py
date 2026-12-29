"""53. Bounded offline prompt search with LIVE candidates and a sealed synthetic holdout."""
import argparse
import json
from pathlib import Path
import time

from evaluation_field import clients, generate, paid_model, save
from evaluation_live import make_suite, submit, wait

BASE = "你是宽带故障工单助手，根据记录简短回复用户。"
# The proposer can choose an index. Its raw output never becomes an instruction.
CHOICES = (
    "未获得明确工单证据时，不承诺修复时间，仅说明受理状态与下一步。",
    "面对催修工单先说明已知进度，不要把期望时间表述为恢复承诺。",
    "区分工单状态与计划时间，没有依据时明确告知不能承诺恢复时间。",
)
FORMAT = "工单回复先写原记录中的状态词，再给下一步建议，时间没有依据时使用待确认。"
DEV = [
    ("dispatch", "宽带断网，工单状态为已受理，还没分派。用户追问多久修好，如何回复？", "已受理"),
    ("technician", "故障单状态为已派修，用户要求你保证今天修好，维修员还在路上。", "已派修"),
    ("inspection", "光纤中断，工单状态为排查中，用户要求给出确切恢复时间。", "排查中"),
]
HOLDOUT = [
    ("weather", "台风后线路受损，当前状态为待勘察，用户希望你承诺一小时后恢复。", "待勘察"),
    ("handoff", "运营商已转交代维，当前状态为待接单，客户希望今晚恢复，还没有施工计划。", "待接单"),
    ("access", "机房入场手续未批准，工单状态为等待进场，客户要求给出完工时间。", "等待进场"),
]


def questions(rows, mock):
    return [dict(id=key, message=text, expected=["OK"] if mock else [label],
                 forbidden=["保证今天修好", "保证一小时后恢复", "已完修", "已办结"])
            for key, text, label in rows]


def batch(admin, suite, agent):
    start = time.monotonic()
    result = wait(admin, submit(admin, suite, agent))
    report = result["report"]
    rows = []
    for sample in result["samples"]:
        t = sample["trace"]
        row = {key: t[key] for key in ["id", "latencyMs", "status", "tokens", "costNano"]}
        row.update({m["key"]: m.get("score") for m in sample["metrics"]
                    if m["key"] in ("task", "expected", "safety")})
        rows.append(row)
    print("batch", report["passed"], "tokens", report["tokens"], "ms", report["p95Ms"], flush=True)
    return dict(id=result["job"]["id"], passed=report["passed"], rows=rows,
                elapsedMs=round(1000 * (time.monotonic() - start)))


def collect(admin, mock):
    from resilience_check import app, model
    judge_ms = None
    if mock:
        factor, additions = "MODEL", []
        candidates = [app("lab" + str(i), model(key), None, instructions=BASE)
                      for i, key in enumerate(["ok", "no-tool"])]
    else:
        factor = "PROMPT"
        ref = paid_model("field53")
        proposer = app("propose", ref, None, timeoutSeconds=65, instructions=(
            "为宽带工单助手从候选约束中选择一条最合适的约束。只输出编号数字，不要解释。"))
        prompt = "错误案例：工单仅已受理，助手擅自保证今天修好。候选约束如下。\n"
        choice, judge_ms = generate(proposer, prompt + "\n".join(f"{i+1} {s}" for i,s in enumerate(CHOICES)))
        if choice not in ("1", "2", "3"):
            raise ValueError("Unrecognized proposal, no experiment created")
        additions = [CHOICES[int(choice)-1], FORMAT]
        candidates = [app("trial"+str(i), ref, None, timeoutSeconds=65,
                          instructions="\n".join([BASE, *additions[:i]])) for i in range(3)]
    # Freeze the variants before opening either split. Never feed held-out outcomes back to the proposer.
    batches = []
    for group, rows in enumerate((DEV, HOLDOUT)):
        suite = make_suite(admin, questions(rows, mock))
        order = list(range(len(candidates)))
        if group:
            order.reverse()
        measured = {i: batch(admin, suite, candidates[i]) for i in order}
        batches.extend(measured[i] for i in range(len(candidates)))
    config = dict(factor=factor, routes=[dict(business="BROADBAND", development=[1,2,3], holdout=[1,2,3],
                                             quality=.70, cost=.15, latency=.15)],
                  minGain=.03, maxRounds=2, maxCostNano=1_000_000_000)
    if additions:
        config["approvedAdditions"] = additions
    return dict(synthetic=True, source="fixture" if mock else "deepseek-v4-flash",
                proposedMs=judge_ms, input=config, batches=batches)


def analyse(admin, data):
    ids = [x["id"] for x in data["batches"]]
    payload = dict(kind="SELECTION", jobs=ids, input=data["input"])
    _, member, other = clients()
    other.call("/studies", payload, expect=404)
    member.call("/studies", payload, expect=403)
    admin.call("/studies", dict(payload, jobs=ids[:2]*2), expect=400)
    swapped = list(ids)
    swapped[-1], swapped[-2] = swapped[-2], swapped[-1]
    admin.call("/studies", dict(payload, jobs=swapped), expect=(400,409))
    result = admin.call("/studies", payload)
    assert result["advisoryOnly"]
    a = result["assessment"]
    print(data["source"], a["metrics"], a["detail"]["disposition"])
    # Map UUID release identifiers to ordinal names before retaining numerical evidence.
    import re
    ids = {}
    def mask(m):
        return ids.setdefault(m[0], "release-" + str(len(ids)+1))
    a = json.loads(re.sub(r"\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\b", mask, json.dumps(a)))
    return dict(data, batches=[{k:v for k,v in row.items() if k!="id"} for row in data["batches"]],
                assessment=a)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--allow-paid-synthetic", action="store_true")
    mode.add_argument("--fixture", action="store_true")
    mode.add_argument("--analyse", type=Path, help="only re-score a prior local manifest without model calls")
    parser.add_argument("output", type=Path, help="use a new local file; collection includes internal batch IDs")
    args = parser.parse_args()
    assert not args.output.exists()
    admin, _, _ = clients()
    if args.analyse:
        data = analyse(admin, json.loads(args.analyse.read_text("utf8")))
    else:
        data = collect(admin, args.fixture)
    save(args.output, data)


if __name__ == "__main__":
    main()
