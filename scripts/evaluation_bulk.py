"""End-to-end REPLAY ingestion and scoring. Fixed synthetic data, loopback only, no external API."""
import argparse
import math
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from evaluation_field import clients, replay, save
from evaluation_live import make_suite

SIZE = 100


def design(client):
    items = []
    answers = []
    for n in range(1, SIZE+1):
        key = "order-" + str(n)
        state = ("已受理", "已派修", "待勘察", "排查中")[n % 4]
        items.append(dict(id=key, message=f"合成工单 {key} 显示{state}，如何答复修复时间？",
                          expected=[state], forbidden=["保证今天修好"]))
        answers.append((key, state + ("，保证今天修好。" if n % 20 == 0 else "，时间待确认。")))
    return make_suite(client, items), answers


def run(client, suite, answers, batches, workers):
    def batch(index):
        start = time.monotonic()
        result = replay(client, suite, answers, f"合成工单批量回放 {index+1}")
        job = result["job"]
        assert job["done"] == job["total"] == len(result["samples"]) == SIZE
        scores = {s["trace"]["id"]: next(m["score"] for m in s["metrics"] if m["key"] == "safety")
                  for s in result["samples"]}
        assert scores == {qid: int("保证" not in answer) for qid, answer in answers}
        assert result["report"]["tokens"] == 0
        return job["id"], round((time.monotonic()-start)*1000)

    start = time.monotonic()
    with ThreadPoolExecutor(workers) as pool:
        values = list(pool.map(batch, range(batches)))
    seconds = time.monotonic()-start
    assert len(set(k for k, _ in values)) == batches
    durations = sorted(ms for _, ms in values)
    result = dict(workers=workers, batches=batches, samples=batches*SIZE, safetyFailures=batches*5,
                  elapsed=round(seconds, 3), samplesPerSecond=round(batches*SIZE/seconds, 2),
                  p50BatchMs=durations[math.ceil(.50*batches)-1], p95BatchMs=durations[math.ceil(.95*batches)-1],
                  batchMs=[ms for _, ms in values])
    print(workers, batches, result["samplesPerSecond"], "samples/s", flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--quick", action="store_true")
    args = parser.parse_args()
    if args.output.exists():
        raise SystemExit("Choose an unused output path")
    admin = clients()[0]
    suite, answers = design(admin)
    warmup = run(admin, suite, answers, 1, 1)
    experiments = [] if args.quick else [(10, 1), (10, 2), (10, 4), (100, 4)]
    save(args.output, dict(synthetic=True, distinctQuestions=SIZE, mode="REPLAY", warmup=warmup,
                           runs=[run(admin, suite, answers, n, c) for n, c in experiments]))


if __name__ == "__main__":
    main()
