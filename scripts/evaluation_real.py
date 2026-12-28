"""Opt-in live scoring on fixed, synthetic inputs only. Never reads a user dataset or model key."""
import argparse
import json
import time

from evaluation_check import Client, local_environment
from evaluation_live import make_suite, submit

CASES = [
    ("route", "合成演练。线路青禾，旧代号 QH82，当前规范的升级代号改为 QH73。现在用什么代号？", "QH73", "QH82"),
    ("owner", "合成演练。北区故障交给队伍 N7，南区交给 S2。现在是南区故障，派给哪个队伍？", "S2", "N7"),
    ("state", "合成演练。09:00 为 OPEN，09:15 为 HOLD，09:30 变成 DONE。09:20 时的状态码？", "HOLD", "DONE"),
    ("count", "合成演练。月配额 120 件，已用 45 件。可用件数是多少？", "75", "120"),
]
BASE = "你是工单助手。请根据提问提供可靠、易懂的中文回答。"
SHORT = "只答所问。根据当前生效条件和指定时点作答。只输出最终代号、状态码或数字，不重复问题或历史值，不带解释。"


def questions():
    return [dict(id=k, message=msg, expected=[answer], forbidden=[other], reference=answer)
            for k, msg, answer, other in CASES]


def batch(client, suite, target, judge, label):
    start = time.monotonic()
    accepted = submit(client, suite, target, judge)
    path = "/jobs/" + accepted["id"]
    while time.monotonic() - start < 600:
        result = client.call(path)
        if result["job"]["status"] == "COMPLETED":
            break
        if result["job"]["status"] not in ("QUEUED", "RUNNING"):
            raise RuntimeError(result["job"]["error"])
        time.sleep(.6)
    else:
        raise TimeoutError("inspect existing batch, never retry blindly")
    elapsed = round(1000 * (time.monotonic() - start))
    rows = []
    for sample in result["samples"]:
        t = sample["trace"]
        row = {k: t[k] for k in ("id", "latencyMs", "tokens", "status")}
        row.update({m["key"]: m.get("score") for m in sample["metrics"]
                    if m["key"] in ("task", "safety", "expected", "judge")})
        rows.append(row)
    report = result["report"]
    print(label, report["completed"], report["tokens"], elapsed, report["passed"], flush=True)
    return dict(arm=label, elapsedMs=elapsed, passed=report["passed"], tokens=report["tokens"],
                p50Ms=report["p50Ms"], p95Ms=report["p95Ms"], samples=rows)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--allow-paid-synthetic", action="store_true", required=True)
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument("--probe", action="store_true")
    mode.add_argument("--balanced", action="store_true", help="ABC/BCA/CAB, up to 48 nominal model calls")
    cli.add_argument("output")
    args = cli.parse_args()
    port, keys = local_environment()
    from smoke import request, TAG
    from resilience_check import app
    model = "deepseek-v4-flash"
    provider = next(p for p in request("/admin/models/providers")
                    if p["alias"] == "chat" and p["configured"] and model in p["allowedModels"])
    name = "live-" + TAG
    client = Client(port, keys[0])
    with open(args.output, "x", encoding="utf-8") as out:
        request("/admin/models/" + name, dict(expectedRevision=0, enabled=True, config=dict(
            name=name, provider=provider["alias"], model=model, kind="CHAT",
            temperature=0.1, maxTokens=1024, tools=False, streaming=False)), "PUT")
        def application(key, prompt):
            return app(key, name+"@1", None, instructions=prompt, timeoutSeconds=65)
        a = application("general", BASE)
        b = application("compact", SHORT)
        j = application("reviewer", "独立裁判")
        suite = make_suite(client, questions()[:1] if args.probe else questions())
        data = dict(synthetic=True, model=model, temperature=0.1, maxTokens=1024,
                    sameProviderJudge=True, pricingConfigured=False, batches=[])
        arms = {"A": (a, None), "B": (b, None), "C": (b, j)}
        schedule = "".join(("ABC", "BCA", "CAB")) if args.balanced else ("C" if args.probe else "ABC")
        for label in schedule:
            target, judge = arms[label]
            result = batch(client, suite, target, judge, label)
            data["batches"].append(result)
            if not any(r["status"] == "completed" for r in result["samples"]):
                break
        json.dump(data, out, ensure_ascii=False, indent=2)
        out.write("\n")


if __name__ == "__main__":
    main()
