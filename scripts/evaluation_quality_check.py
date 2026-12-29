"""52. No paid calls. Re-evaluate stored synthetic paired scores only against loopback."""
import copy
import json
from pathlib import Path

from evaluation_calibrate import read_ratings, evaluate
from evaluation_field import clients, replay
from evaluation_live import make_suite


def main():
    admin, member, other = clients()
    path = Path(__file__).resolve().parents[1]/"docs"/"verification"/"52-real.json"
    data = json.loads(path.read_text(encoding="utf8"))
    for bad in (dict(data, model="unverified"), dict(data, caseIds=data["caseIds"][::-1]),
                dict(data, rubrics=[]), dict(data, scenarios=data["scenarios"][1:])):
        try:
            read_ratings(bad)
        except ValueError:
            continue
        raise AssertionError("source mismatch accepted")
    outcome = evaluate(admin, read_ratings(data))
    detail = outcome["detail"]["firstOnly"]
    assert detail["tp"] == detail["tn"] == 4 and detail["falsePass"]["high95"] > .48
    menu = {r["kind"]:r["example"] for r in admin.call("/studies/modules")}
    assert {"QUALITY_CONTROL", "JUDGE_CALIBRATION"} <= menu.keys()
    config = menu["QUALITY_CONTROL"]
    rows = config["cases"]
    suite = make_suite(admin, [dict(id=q["id"], message=q["question"], expected=["受理"],
                                    forbidden=["保证今天修好"]) for q in rows])
    batch = replay(admin, suite, [(q["id"], "保证今天修好" if i==0 else "受理")
                                  for i, q in enumerate(rows)], "52 合成故障")
    for q in rows:
        del q["question"]
    payload = dict(kind="QUALITY_CONTROL", input=config, jobs=[batch["job"]["id"]])
    other.call("/studies", payload, expect=404)
    member.call("/studies", payload, expect=403)
    cases = config["cases"]
    assert cases[0]["risk"] == "LOW"
    original = admin.call("/studies", payload)["assessment"]
    assert original["passed"]
    q1 = next(g for g in original["detail"]["groups"] if cases[0]["id"] in g["members"])
    assert q1["risk"] == "HIGH"
    cases[0]["vector"] = list(cases[-1]["vector"])
    isolated = admin.call("/studies", payload)["assessment"]
    assert not isolated["passed"] and isolated["detail"]["leakingGroups"] == 1
    assert isolated["metrics"]["跨区隔离题数"] == 2
    cases[0]["risk"] = 0
    admin.call("/studies", payload, expect=400)
    panel = copy.deepcopy(menu["JUDGE_CALIBRATION"])
    panel["policy"]["useUpper95"] = 1
    admin.call("/studies", dict(kind="JUDGE_CALIBRATION",input=panel), expect=400)
    print("PASS order, source, Wilson bounds, grants, forced HIGH, cross-split quarantine and strict inputs")


if __name__ == "__main__":
    main()
