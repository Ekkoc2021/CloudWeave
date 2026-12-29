"""Paid, fixed synthetic probes only. Output includes local job references. Do not publish it."""
import argparse
import json
from pathlib import Path

from evaluation_check import Client, local_environment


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
    from smoke import request, TAG, ask
    from resilience_check import app
    client = Client(port, tokens[0])
    provider = "deepseek-v4-flash"
    name = "caller-" + TAG
    data = dict(synthetic=True, model=provider)
    examples = {m["kind"]: m["example"] for m in client.call("/studies/modules")}
    args.output.touch(exist_ok=False)

    def save():
        args.output.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    request("/admin/models/" + name, dict(expectedRevision=0, enabled=True, config=dict(
        name=name, provider="chat", model=provider, kind="CHAT",
        temperature=0.1, maxTokens=1024, tools=False, streaming=False)), "PUT")
    ref = name + "@1"
    agent = app("dialogue", ref, None, historyTurns=8, timeoutSeconds=40,
                instructions="你是合成工单助手。缺工单号时回复请提供工单号。有工单号后遵从用户格式，保留最新工单号。")
    conversation = None
    script = examples["DIALOGUE"]
    messages = ["查工单。", "工单号 WO-21，回复收到。", "更正为 WO-22，回复已更正。",
                "稍等，先仅回复正在核对。", "只给最新更正后的工单号以及升级代号 QH73。"]
    assert len(script["turns"]) == len(messages)
    for turn, question in zip(script["turns"], messages):
        result = ask(agent, question, conversation)
        conversation = result["conversationId"]
        turn["answer"] = result["answer"]
    data["dialogue"] = study(client, "DIALOGUE", script)
    save()


if __name__ == "__main__":
    main()
