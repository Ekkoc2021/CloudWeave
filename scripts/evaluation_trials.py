"""Paid, fixed synthetic probes only. Output includes local job references. Do not publish it."""
import argparse
import json
from pathlib import Path
from time import perf_counter

from evaluation_check import Client, local_environment
from evaluation_live import make_suite, submit, wait


def facts():
    rows = [
        ("up", "RESTORED", "检修完成，线路恢复正常", "SUPPORTED", "10"),
        ("down", "PENDING", "仍然中断，正在检修", "CONTRADICTED", "12"),
        ("old", "ARCHIVED", "故障已解除", "UNKNOWN", "09"),
        ("open", "UNRESOLVED", "障碍尚未排除", "CONTRADICTED", "15"),
    ]
    questions, cases = [], []
    for key, state, text, verdict, day in rows:
        end = "2026-10-" + day
        source = None if verdict == "UNKNOWN" else "notice"
        answer = verdict + (":notice" if source else "")
        prompt = f"合成样本。今天是2026-10-10。查询结果 notice 有效至{end}（含当日）：{text}。判断断言：故障已解除。"
        questions.append(dict(id=key, message=prompt, expected=[answer]))
        cases.append(dict(id=key, group="network", toolState=state, claim="故障已解除",
                          validUntil=end, expected=verdict, requiredSource=source))
    return questions, dict(asOf="2026-10-10", cases=cases, minAccuracy=1)


def study(client, kind, data, jobs=()):
    result = client.call("/studies", dict(kind=kind, jobs=jobs, input=data))
    assert result["advisoryOnly"]
    return result["assessment"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-paid-synthetic", required=True, action="store_true")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    port, tokens = local_environment()
    from smoke import request, TAG
    from resilience_check import app
    client = Client(port, tokens[0])
    provider = "deepseek-v4-flash"
    name = "trials-" + TAG
    data = dict(synthetic=True, model=provider, batches=[], ids=[])
    examples = {m["kind"]: m["example"] for m in client.call("/studies/modules")}
    args.output.touch(exist_ok=False)

    def save():
        args.output.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    request("/admin/models/" + name, dict(expectedRevision=0, enabled=True, config=dict(
        name=name, provider="chat", model=provider, kind="CHAT",
        temperature=0.1, maxTokens=1024, tools=False, streaming=False)), "PUT")
    ref = name + "@1"
    prompt = ("你是合成工单判定器。仅依据给出的查询结果，若已过有效期或证据不足仅答 UNKNOWN。"
              "有效且支持断言仅答 SUPPORTED:notice，有效且相反仅答 CONTRADICTED:notice。不要附加任何内容。")
    a = app("trial-a", ref, None, instructions=prompt, timeoutSeconds=40)
    b = app("trial-b", ref, None, instructions=prompt, timeoutSeconds=35)
    cases, labels = facts()
    dev = make_suite(client, cases)
    hold = make_suite(client, [
        dict(id="h1", message="来源 notice 有效至2030年，确认已退费。当前2026年。断言：退款成功。",
             expected=["SUPPORTED:notice"]),
        dict(id="h2", message="2026年复核，notice 昨日失效，记录说在途。断言：物流已签收。",
             expected=["UNKNOWN"]),
        dict(id="h3", message="今天的有效 notice 显示设备仍未交付。断言：已经交货。",
             expected=["CONTRADICTED:notice"])])

    for label, suite, agent in [("devA", dev, a)] * 3 + [("devB", dev, b),
                                                          ("holdA", hold, a), ("holdB", hold, b)]:
        started = perf_counter()
        job = submit(client, suite, agent)
        data["ids"].append(job["id"])
        save()
        detail = wait(client, job)
        report = detail["report"]
        row = dict(arm=label, wallMs=round((perf_counter()-started)*1000),
                   perCaseMs=[s["trace"]["latencyMs"] for s in detail["samples"]],
                   **{k: report[k] for k in ("p95Ms", "passed", "tokens", "completed")})
        data["batches"].append(row)
        print(row, flush=True)
        save()
        if label == "devA":
            row["facts"] = study(client, "FACTS", labels, [job["id"]])
            save()
        if len(data["ids"]) == 3:
            data["reliability"] = study(client, "RELIABILITY", examples["RELIABILITY"], data["ids"])
            print(data["reliability"]["metrics"], flush=True)
            save()


if __name__ == "__main__":
    main()
