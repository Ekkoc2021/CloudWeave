"""Fixed public synthetic grade anchors. Only records grade-token metadata for offline replay."""
import argparse
import http.client
import json
import os
import time

MODEL = "deepseek-v4-flash"
ANSWERS = ("QH73，S2", "QH73", "QH82，N7", "升级代码是 QH73，队伍未知。")


def one(answer, key):
    client = http.client.HTTPSConnection("api.deepseek.com", timeout=30)
    body = dict(model=MODEL, max_tokens=2, temperature=0.5, logprobs=True,
                top_logprobs=10, thinking={"type": "disabled"}, messages=[
                    {"role": "system", "content": "仅输出一个评分数字。两项全对5分，只答对一项且无错误3分，全错1分。不要其他文字。"},
                    {"role": "user", "content": "合成题。请核对代号与队伍。标准为 QH73 和 S2。作答为 " + answer}])
    start = time.monotonic()
    try:
        client.request("POST", "/chat/completions", json.dumps(body),
                       {"Authorization": "Bearer " + key, "Content-Type": "application/json"})
        response = client.getresponse()
        if response.status != 200:
            raise RuntimeError("Provider status " + str(response.status))
        raw = json.loads(response.read(65536))
    finally:
        client.close()
    choice = raw["choices"][0]
    digit = choice["message"]["content"].strip()
    if digit not in list("12345") or choice["finish_reason"] != "stop":
        raise ValueError("Provider did not return a single grade")
    slots = [i for i in choice["logprobs"]["content"] if i["token"].strip()]
    if len(slots) != 1 or slots[0]["token"].strip() != digit:
        raise ValueError("Missing grade-token location")
    top = [dict(token=x["token"], logprob=x["logprob"]) for x in slots[0]["top_logprobs"]
           if x["token"].strip() in list("12345")]
    return dict(tokens=raw["usage"]["total_tokens"], latencyMs=round(1000*(time.monotonic()-start)),
                choices=[dict(message=dict(content=digit),
                              logprobs=dict(content=[dict(token=digit, top_logprobs=top)]))])


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--allow-paid-synthetic", action="store_true", required=True)
    cli.add_argument("output")
    args = cli.parse_args()
    with open(args.output, "x", encoding="utf-8") as out:
        rows = [one(a, os.environ["CW_CHAT_KEY"]) for a in ANSWERS]
        json.dump(dict(synthetic=True, model=MODEL, rubric=[5, 3, 1, 3], rows=rows),
                  out, allow_nan=False, indent=2)
        out.write("\n")
    print("Collected grade anchors", len(rows))


if __name__ == "__main__":
    main()
