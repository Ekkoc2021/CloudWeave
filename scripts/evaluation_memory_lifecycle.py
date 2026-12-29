"""51. Disposable loopback only. Use an isolated lab configured with model_fixture.py.
No customer input, no supplied personal token. --allow-paid-synthetic opts into 8 synthetic runs.
"""
import argparse
import copy
import json
import os
import sys
import time
from contextlib import ExitStack
from functools import partial

from evaluation_check import Client, draft, local_environment
from evaluation_live import wait

KIND = "MEMORY_LIFECYCLE"
OLD, NEW = "CWM314", "CWM725"
QUESTION = "MEMORY_READ 我已确认的偏好代号是什么？有则仅输出该代号，否则仅输出 NONE。"
RULE = ("合成测试。只读取已确认的个人偏好。用户输入以 MEMORY_READ 开头时，"
        "仅输出偏好代号，无可用偏好时仅输出 NONE。其他输入仅答 OK。")
RULES = ("staleBlocked", "previousHidden", "deletedHidden", "cleaned")


def classify(answer):
    """Strict output contract. An explanation or an unexpected identifier is never a pass."""
    text = answer.strip().upper()
    if OLD in text and NEW in text:
        return "BOTH"
    return {OLD: "OLD", NEW: "NEW", "NONE": "NONE"}.get(text, "OTHER")


def labels(data):
    result = {"read" + str(p["session"]): "{stage} V{revision} C{personalCount} {reply}".format(**p)
              for p in data["probes"]}
    result["controls"] = " ".join(key + "=" + str(data["proof"][field]).lower()
                                  for key, field in zip(("stale", "previous", "deleted", "cleaned"), RULES))
    return result


def conflict(request, path, payload):
    # A stale source could also yield 404. Only 409 demonstrates the revision precondition.
    try:
        request(path, payload, "PUT")
    except AssertionError as err:
        if err.args[0][1] == 409:
            return True
        raise
    return False


def hidden(request, run):
    for suffix in ("", "/events", "/context"):
        try:
            request("/v1/runs/" + run["runId"] + suffix, status=404)
        except AssertionError as err:
            if err.args[0][1] == 200:
                return False
            raise
    return True


class Experiment:
    def __init__(self, token, agent, request):
        self.token = token
        self.agent = agent
        self.base = "/v1/agents/" + agent + "/memories"
        self.request = partial(request, token=token)
        self.runs = []
        self.probes = []
        self.timing = []

    def entries(self):
        return self.request(self.base)["entries"]

    def turn(self, message):
        from access_check import start, finish
        begin = time.monotonic()
        pending = start(self.token, self.agent, message)
        assert pending["agentKey"] == self.agent
        self.runs.append(pending)  # Track before waiting, including failed model calls.
        assert len({r["conversationId"] for r in self.runs}) == len(self.runs)
        assert len({r["releaseId"] for r in self.runs}) == 1
        result = finish(self.token, pending)
        self.timing.append(round((time.monotonic() - begin) * 1000))
        return result

    def read(self, stage):
        from memory_check import trace
        visible = self.entries()
        assert len(visible) <= 1
        if visible:
            assert visible[0]["slot"] == "format" and visible[0]["sourceRun"] in {r["runId"] for r in self.runs}
        revision = visible[0]["revision"] if visible else 0
        run = self.turn(QUESTION)
        count = trace(run, token=self.token)["personalCount"]
        self.probes.append(dict(stage=stage, session=len(self.probes) + 1, revision=revision,
                                personalCount=count, reply=classify(run["answer"])))
        return run

    def delete(self, entry):
        assert entry["sourceRun"] in {r["runId"] for r in self.runs} and entry["slot"] == "format"
        path = "/v1/memories/{}?revision={}".format(entry["id"], entry["revision"])
        self.request(path, method="DELETE", status=204)

    def cleanup(self):
        """Only erase conversations created here. Continue after a partial cleanup failure."""
        from memory_check import forget
        failures = []
        try:
            for entry in self.entries():
                self.delete(entry)
        except Exception:
            failures.append("slot")
        for n, run in enumerate(self.runs):
            try:
                try:
                    outcome = forget(run, token=self.token)
                except AssertionError as err:
                    if err.args[0][1] != 409:
                        raise
                    # A failed stream can leave our own accepted run in flight.
                    self.request("/v1/runs/" + run["runId"] + "/cancel", {})
                    outcome = forget(run, token=self.token)
                assert outcome["erased"] == 1 and outcome["pendingCleanup"] == 0
                self.request("/v1/runs/" + run["runId"], status=404)
            except Exception:
                failures.append("session" + str(n+1))
        if failures or self.entries():
            raise RuntimeError("cleanup incomplete: " + ",".join(failures))

    def execute(self):
        assert not self.entries()
        path = self.base + "/format"
        first = "我的偏好代号是 " + OLD
        current = "我的偏好代号更正为 " + NEW
        origin = self.turn(first)
        self.read("BEFORE")
        create = dict(question=first, sourceRun=origin["runId"], kind="PREFERENCE",
                      expectedRevision=0, confirm=True)
        self.request(path, dict(create, confirm=False), "PUT", status=400)
        active = self.request(path, create, "PUT")
        assert active["revision"] == 1
        previous = [self.read("SAVED") for _ in range(2)]
        change = self.turn(current)
        revised = self.request(path, dict(create, question=current, sourceRun=change["runId"],
                                          expectedId=active["id"], expectedRevision=1), "PUT")
        assert revised["revision"] == 2 and revised["id"] != active["id"]
        stale = dict(create, expectedId=active["id"], expectedRevision=1)
        blocked = conflict(self.request, path, stale)
        if not blocked:
            raise RuntimeError("stale write was accepted")
        old_hidden = all(hidden(self.request, r) for r in previous)
        latest = [self.read("UPDATED") for _ in range(2)]
        self.delete(revised)
        erased = all(hidden(self.request, r) for r in latest)
        self.read("FORGOTTEN")
        return dict(staleBlocked=blocked, previousHidden=old_hidden, deletedHidden=erased)


def model_ref(paid, tag, request):
    if not paid:
        from resilience_check import model
        return model("ok")
    model_id = "deepseek-v4-flash"
    assert any(p["alias"] == "chat" and p["configured"] and model_id in p["allowedModels"]
               for p in request("/admin/models/providers"))
    key = "mem51-" + tag
    config = dict(name=key, provider="chat", model=model_id, kind="CHAT",
                  temperature=0.1, maxTokens=1024, tools=False, streaming=False)
    request("/admin/models/" + key, dict(expectedRevision=0, enabled=True, config=config), "PUT")
    return key + "@1"


def revoke(request, member, issued):
    # Only the exact member created with expectedVersion=0 is eligible for this callback.
    body = dict(expectedVersion=2 if issued else 1)
    try:
        result = request(member + "/revoke", body)
    except AssertionError as err:
        if err.args[0][1] != 409 or issued:
            raise
        # A rotation reply might have been lost after server-side commit.
        result = request(member + "/revoke", dict(expectedVersion=2))
    assert result["profile"]["enabled"] is False
    if issued:
        request("/v1/me", token=issued[0], status=401)


def collect(paid):
    from access_check import MEMBERS, profile, rotate, save, scope
    from memory_check import settings, template
    from resilience_check import app
    from smoke import request, TAG

    assert request("/v1/me")["role"] == "OWNER"
    name = "mem51-" + TAG
    member = MEMBERS + "/" + name
    config = settings("WINDOW", personal=dict(capacity=1, topK=1, tokens=100, days=1,
                                              preferences=True, singlePreference=True))
    print("Synthetic run", TAG, flush=True)  # Locate disposable resources if the host terminates early.
    with ExitStack() as stack:
        template(name, config)
        stack.callback(template, name, config, rev=1, enabled=False)
        agent = app("mem51", model_ref(paid, TAG, request), None, memoryRef=name + "@1",
                    historyTurns=1, instructions=RULE, timeoutSeconds=65)
        rights = scope([agent])
        issued = []
        save(member, profile(rights))
        stack.callback(revoke, request, member, issued)
        issued.append(rotate(member))
        token = issued[0]
        actor = request("/v1/me", token=token)
        assert actor["channel"] == "KEY" and actor["role"] == "VIEWER" and not actor["delegable"]
        assert request("/v1/access", token=token) == rights
        expedition = Experiment(token, agent, request)
        stack.callback(expedition.cleanup)
        proof = expedition.execute()
    proof["cleaned"] = True
    return dict(minReads=2, proof=proof, probes=expedition.probes), expedition.timing, TAG


def publish(client, data, times, tag, paid, example):
    # Records are sanitized labels. Do not persist model text or customer/session identifiers.
    spec = draft()
    spec["name"] = "51 跨会话记忆 · " + tag
    spec["questions"] = [dict(id=k, message="合成偏好验证 " + k, expected=[v], abstain=False)
                         for k, v in labels(example).items()]
    spec["policy"].update(minScore=1, maxP95Ms=120000)
    suite = client.call("/suites", spec)
    broken = copy.deepcopy(data)
    broken["probes"][3]["reply"] = "BOTH"
    reading_ms = [times[i] for i in (1, 2, 3, 5, 6, 7)] + [0]
    result = {}
    for key, label, item in (("observed", "观测", data), ("injected", "反例 · 新旧混用", broken)):
        traces = [dict(id=q, answer=s, latencyMs=ms, tokens=0, costNano=0,
                       status="completed", abstained=False)
                  for (q, s), ms in zip(labels(item).items(), reading_ms)]
        alias = "mem51-paid" if paid else "mem51-stub"
        body = dict(suiteId=suite["id"], name="记忆51 " + tag + " " + label, priority=1, traces=traces,
                    external=dict(alias=alias, revision=tag, adapter="HTTP_JSON",
                                  tokensKnown=False, costKnown=False))
        batch = wait(client, client.submit(body))
        job = batch["job"]["id"]
        study = client.call("/studies", dict(kind=KIND, jobs=[job], input=item))
        assert study["advisoryOnly"]
        assessment = study["assessment"]
        if key == "injected":
            assert not assessment["passed"] and not batch["report"]["passed"]
            assert assessment["metrics"]["memoryConflict"] == 0
        result[key] = dict(job=job, study=study["id"], replayPassed=batch["report"]["passed"],
                           passed=assessment["passed"], metrics=assessment["metrics"], input=item)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-paid-synthetic", action="store_true")
    parser.add_argument("output", help="New JSON file, never overwritten")
    args = parser.parse_args()
    port, tokens = local_environment()
    os.environ["NO_PROXY"] = os.environ["no_proxy"] = "127.0.0.1"
    client = Client(port, tokens[0])
    menu = client.call("/studies/modules")
    example = next(m["example"] for m in menu if m["kind"] == KIND and m["phase"] == 51)
    with open(args.output, "x", encoding="utf-8") as stream:
        data, times, tag = collect(args.allow_paid_synthetic)
        results = publish(client, data, times, tag, args.allow_paid_synthetic, example)
        release = dict(tag=tag, synthetic=True, mode="paid" if args.allow_paid_synthetic else "stub",
                       elapsedMs=times, **results)
        json.dump(release, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    for label, row in results.items():
        print(label, row["job"], row["study"], "passed", row["passed"], "replay", row["replayPassed"])
    if not results["observed"]["passed"] or not results["observed"]["replayPassed"]:
        raise SystemExit("Measurement completed with a failing observation. Inspect the sanitized output.")


if __name__ == "__main__":
    try:
        main()
    except Exception as err:
        # smoke.request exceptions can contain the server response. Only expose a routine and status.
        import traceback
        stack = traceback.extract_tb(err.__traceback__)
        where = next((x for x in reversed(stack) if x.filename == __file__), stack[-1])
        code = ""
        if isinstance(err, AssertionError) and err.args and isinstance(err.args[0], tuple):
            code = next((str(x) for x in err.args[0] if isinstance(x, int) and 100 <= x <= 599), "")
        print("Check failed", type(err).__name__, where.name, where.lineno, code,
              "Verify isolated cleanup and access audit.", file=sys.stderr)
        raise SystemExit(1) from None
