"""Shared synthetic-only lab helpers. No user files, customer identifiers or secrets in results."""
import json
import time
import uuid

from evaluation_check import Client, local_environment


def clients():
    port, tokens = local_environment()
    return tuple(Client(port, token) for token in tokens)


def paid_model(prefix, max_tokens=1024):
    clients()
    from smoke import TAG, request
    model = "deepseek-v4-flash"
    assert any(p["alias"] == "chat" and p["configured"] and model in p["allowedModels"]
               for p in request("/admin/models/providers"))
    name = prefix + "-" + TAG
    config = dict(name=name, provider="chat", model=model, kind="CHAT",
                  temperature=.1, maxTokens=max_tokens, streaming=False, tools=False)
    request("/admin/models/" + name, dict(expectedRevision=0, enabled=True, config=config), "PUT")
    return name + "@1"


def generate(app, text):
    """One task, no automatic resubmission when the worker or network times out."""
    from smoke import request
    from resilience_check import begin
    start = time.monotonic()
    rid = begin(app, text)
    while time.monotonic() - start < 90:
        run = request("/v1/runs/" + rid)
        if run["status"] not in ("queued", "running"):
            if run["status"] != "completed":
                raise RuntimeError("Inspect terminal run in the isolated console")
            assert run["agentKey"] == app and run["answer"].strip()
            return run["answer"].strip(), round(1000 * (time.monotonic() - start))
        time.sleep(.15)
    raise TimeoutError("Check existing task")


def save(path, data):
    with open(path, "x", encoding="utf8", newline="\n") as f:
        json.dump(data, f, ensure_ascii=False, indent=2, allow_nan=False)
        f.write("\n")


def replay(client, suite, answers, label, **fields):
    from evaluation_live import wait
    payload = dict(suiteId=suite, name=label, priority=0,
                   traces=[dict(id=key, answer=text, abstained=False, latencyMs=25,
                                tokens=0, costNano=0, status="completed")
                           for key, text in answers], **fields)
    return wait(client, client.submit(payload, key=uuid.uuid4().hex))
