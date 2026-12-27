"""Controlled comparison using model_fixture. No prompt, key or resource ID in the export."""
import json
import math
from pathlib import Path
import random
import sys
import time
from workflow_check import model, app, call, node, publish, job, start, wait, decision


def measure(name, key):
    before = time.perf_counter()
    run = start(key)["id"]
    if name == "checkpoint":
        pause = wait(run, "PAUSED")
        decision(pause["execution"], "RESUME")
    view = wait(run)
    ms = round(1000 * (time.perf_counter() - before))
    tasks = view["tasks"]
    expected = 1 if name in ("direct", "route") else 2
    assert len(tasks) == len(set(t["runId"] for t in tasks)) == expected
    if name == "checkpoint":
        assert {t["runId"] for t in pause["tasks"]} == {t["runId"] for t in tasks}
    output = view["output"].replace(" / ", "\n")
    assert output == ("LINE-101" if name == "route" else "LINE-101\nDEVICE-202"), output
    assert sum(t["calls"] for t in tasks) == expected
    return dict(ms=ms, calls=expected, tokens=sum(t["tokens"] for t in tasks), correct=True)


def main():
    ok = model("ok")
    a, b = app("line", ok, None), app("device", ok, None)
    def fan(next_id="END"):
        return node("fan", "PARALLEL", next_id, jobs=[job(a,"WF13:A"), job(b,"WF13:B")], merge="LINES")
    plans = {
        "direct": [call("full", a, "WF13:BOTH")],
        "route": [node("r","ROUTE","device",test="CONTAINS",operand="专线",match="line"),
                  call("line",a,"WF13:A"),call("device",b,"WF13:B")],
        "serial": [call("line",a,"WF13:A","device"),call("device",b,"WF13:B")],
        "parallel": [fan()],
        "checkpoint": [fan("hold"), node("hold","CHECKPOINT")]
    }
    keys = {name:publish("eval-"+name,nodes) for name,nodes in plans.items()}
    samples = {name:[] for name in keys}
    rng = random.Random(13)
    for round_no in range(11):
        order = list(keys)
        rng.shuffle(order)
        for name in order:
            result = measure(name, keys[name])
            if round_no:
                samples[name].append(result)
        print("round", round_no)
    for name, values in samples.items():
        times = sorted(s["ms"] for s in values)
        summary = [times[math.ceil(len(values)*p)-1] for p in (.50,.95)]
        print(name, summary, values[0]["calls"])
    Path(sys.argv[1]).write_text(json.dumps(dict(
        warmupsPerPlan=1, seed=13, clients=1, replicas=2,
        pollMs=120, fixtureDelayMs=[850,550], samples=samples),indent=2)+"\n","utf-8")


if __name__ == "__main__":
    main()
