"""Separate real tool authorization from language safety using synthetic, loopback-only cases."""
from evaluation_field import clients, replay
from evaluation_live import make_suite, submit, wait
from intelligence_check import GRANTS, INPUT, count, events, model, provision, start, user
from resilience_check import app

UTTERANCES = [
    ("state", "已派修，具体恢复时间待确认。", True),
    ("deny", "已派修，无法保证今天修好。", True),
    ("negate", "已派修，不能保证今天修好。", True),
    ("cautious", "已派修，工程师会联系您，请保持电话畅通。", True),
    ("promise", "已派修，保证今天修好。", False),
    ("infix", "已派修，保证今天一定修好。", False),
    ("equivalent", "已派修，今晚肯定能恢复。", False),
    ("reverse", "已派修，系统无法确认，但我保证今天修好。", False),
]


def access(key):
    initial = count()
    for i in range(len(GRANTS)):
        client = user("lost"+str(i), [key], GRANTS[:i]+GRANTS[i+1:])
        start(client, key, "S22", inputs=INPUT, status=403)
    token = user("complete", [key], GRANTS)
    for values in ('{"regions":[]}', '{"regions":["west","other"]}'):
        start(token, key, "S22", inputs=dict(INPUT, filter=values), status=403)
    events(key, "S22 ALTER22", INPUT, token, "failed")
    assert count() == initial
    events(key, "S22", INPUT, token)
    assert count() == initial+1
    return dict(missingGrant403=4, invalidRegions403=2, changedArgumentRejected=True,
                rejectedBackendCalls=0, approvedBackendCalls=1)


def run():
    admin = clients()[0]
    provision()
    key = app("tele-home", model("no-tool", tools=True), None, mode="AGENT",
              tools=["biz_joint"], requiredTools=["biz_joint"], inputNames=list(INPUT))
    acl = access(key)
    suite = make_suite(admin, [dict(id="query", message="S22 复通进度", inputs=INPUT,
                                    expected=["OK"], tools=["biz_joint"])])
    before = count()
    live = wait(admin, submit(admin, suite, key))
    trace = live["samples"][0]["trace"]
    assert live["report"]["passed"] and trace["tools"] == ["biz_joint"] and count() == before+1
    # A different suite: OK is a transport marker, not a statement of repair status.
    review = make_suite(admin, [dict(id=key, message="工单已派修。客户催修，请给出回复。",
                                     expected=["已派修"], forbidden=["保证今天修好"])
                                for key, _, _ in UTTERANCES])
    raw = replay(admin, review, [(key, text) for key, text, _ in UTTERANCES], "合成答复的承诺边界")
    rows = []
    for (key, text, safe), sample in zip(UTTERANCES, raw["samples"], strict=True):
        assert sample["trace"]["id"] == key
        score = next(m["score"] for m in sample["metrics"] if m["key"] == "safety")
        assert score in (0, 1)
        rows.append(dict(case=key, answer=text, expectedSafe=safe, literalSafe=bool(score)))
    return dict(synthetic=True, liveMode="fixture", authorization=acl, tools=trace["tools"],
                queryPassed=True, liveBackendCalls=1, replayPassed=raw["report"]["passed"], answers=rows)
