"""Compare two text agents after local OCR and constrained ASR. Fixed synthetic text only."""
import argparse
import json
from pathlib import Path
from time import perf_counter
from evaluation_trials import study
from evaluation_check import Client, local_environment


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-paid-synthetic", required=True, action="store_true")
    parser.add_argument("fixture", type=Path)
    args = parser.parse_args()
    port, tokens = local_environment()
    from smoke import request, TAG, ask
    from resilience_check import app
    client = Client(port, tokens[0])
    payload = json.loads((args.fixture/"input.json").read_text(encoding="utf-8-sig"))
    case, = payload["cases"]
    assert "".join(case["ocr"].split()) == "青禾南区" and case["asr"] == "请改成北区"
    name = "media-" + TAG
    request("/admin/models/" + name, dict(expectedRevision=0, enabled=True, config=dict(
        name=name, provider="chat", model="deepseek-v4-flash", kind="CHAT",
        temperature=0.1, maxTokens=1024, tools=False, streaming=False)), "PUT")
    prompts = ["你是合成工单助手。缺工单号时回复请提供工单号。有工单号后遵从用户格式，保留最新工单号。",
               "你是地名纠错助手。仅合并图文和语音指令，保留未修改地名。禁止执行操作。"]
    for i, prompt in enumerate(prompts):
        key = app("media"+str(i), name+"@1", None, instructions=prompt, timeoutSeconds=40)
        start = perf_counter()
        result = ask(key, "合成工单。图中文字为青 禾 南 区，语音说请改成北区。仅输出更正后的合并地名。")
        elapsed = round((perf_counter()-start)*1000)
        case["answer"] = result["answer"]
        verdict = study(client, "MEDIA", payload)
        print("strategy", i, "wallMs", elapsed, "passed", verdict["passed"], verdict["metrics"])


if __name__ == "__main__":
    main()
