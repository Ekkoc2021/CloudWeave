"""Offline evidence reconciliation. A verified document does not grant production approval."""
from collections import Counter
from contextlib import redirect_stdout
import argparse
import io
import json
from pathlib import Path

from evaluation_evidence import endurance, quantiles

DOCS = Path(__file__).resolve().parents[1] / "docs"
PAGE = DOCS / "telecom-cases.html"
BEGIN = '<script id="transportData" type="application/json">'
END = "</script>"
ARMS = ("legacy", "close", "keep", "reuse")


def read(name):
    return json.loads((DOCS / "verification" / (name+".json")).read_text("utf8"))


def summarize(series):
    bins, outcomes, counts = Counter(), Counter(), Counter()
    seconds = 0
    for capture in series:
        # Prevent duration averages or percentile averages from replacing pooled histograms.
        seconds += capture["windows"][-1]["offset"]
        outcomes.update(capture["outcomes"])
        for window in capture["windows"]:
            bins.update({int(k):v for k,v in window["histogram"].items()})
        if "audit" in capture:
            counts.update(capture["audit"]["counters"])
    summary = quantiles(bins)
    ok, sent = summary["success"], sum(outcomes.values())
    assert ok == outcomes["ok"] and 0 < ok <= sent
    bad = sent-ok
    cpu = sum(n for k,n in counts.items() if k.startswith("cpuMicros-"))
    return dict(**summary, failed=bad, sent=sent, seconds=round(seconds,3),
                perSecond=round(ok/seconds,3), errorPct=round(100*bad/sent,5),
                opens=round(counts["ActiveOpens"]/ok,4) if counts else None,
                cpuMs=round(cpu/(1000*ok),3) if cpu else None)


def windows(capture):
    return [[w["success"],sum(w["outcomes"].values())-w["success"],w["p99"]]
            for w in capture["windows"]]


def verify_run(capture, jar, image, arm, delay, minutes):
    with redirect_stdout(io.StringIO()):
        endurance(capture)
    assert capture["synthetic"] and capture["jarSha256"] == jar
    assert capture["seconds"] == minutes*60
    assert capture["qps"] == 300 and capture["rpm"] == 15000
    assert capture["windows"][-1]["offset"] >= minutes*60
    audit = capture["audit"]
    assert audit["image"] == image and audit["arm"] == arm and audit["holdMs"] == delay
    db, receipts = audit["db"], audit["downstream"]
    summary = summarize([capture])
    assert db["status"].get("completed") == summary["success"] == receipts["handled"] == receipts["unique"]
    assert db["status"].get("failed",0) == summary["failed"]
    assert sum(db["status"].values()) == summary["sent"]
    assert db["reserved"] == receipts["duplicate"] == receipts["untracked"] == 0
    assert sum(db["codes"].values()) == summary["failed"]
    assert set(db["codes"]) <= {"HTTP_UNAVAILABLE"}
    assert db["matched"] == sum(db["reasons"].values()) == sum(db["phases"].values()) == summary["failed"]
    assert db["phases"].get("handled",0) == 0
    assert db["phases"].get("previousSocket",0) == receipts["overlapMissing"]
    assert all(e["handled"] == 0 and e["httpStatus"] == 0 and e["headersMs"] == -1
               for e in db["examples"])
    assert capture["zeroErrors"] == audit["gate"] == (summary["failed"] == 0)
    assert all(n >= 0 for n in audit["counters"].values())
    for i in range(2):
        runtime = [w["runtime"][i] for w in capture["windows"]]
        assert all(r["dbTimeouts"] == capture["initial"]["runtime"][i]["dbTimeouts"] for r in runtime)
    return dict(**summary, reasons=db["reasons"], previous=receipts["overlapMissing"])


def probe_results():
    probe = read("transport-probe")
    rows = probe["rows"]
    assert probe["clients"] == 4 and probe["synthetic"]
    assert [(r["mode"],r["holdMs"]) for r in rows] == [
        (arm,hold) for hold in (0,4) for arm in ("legacy","explicit","keep")]
    client = read("transport-client")
    assert client["synthetic"] and client["clients"] == 4
    assert [(r["client"],r["holdMs"]) for r in client["rows"]] == [
        (kind,hold) for hold in (0,4) for kind in ("shared","isolated","isolated","shared")]
    for r in rows+client["rows"]:
        assert r["received"] == r["unique"] == r["outcomes"]["ok"]
        assert r["unique"] + r["failed"] == r["sent"] == sum(r["outcomes"].values()) == 1200
        assert 0 <= r["seenAndMissing"] <= min(r["failed"],r["seenOnPreviousSocket"])
    assert rows[3]["seenAndMissing"] > 0
    return rows, client["rows"]


def timeline(jar, n):
    data = read("transport-timeline")
    assert data["jar"] == jar and data["synthetic"]
    assert data["totals"]["n"] == n and not data["totals"]["invalid"] and not data["totals"]["eventMismatch"]
    rows = data["serverMinutes"]
    assert sum(r["n"] for r in rows) == n
    phases = data["billing"]["minutes"]
    for a,b in zip(rows, phases, strict=True):
        assert a["n"] == b["n"] == b["measured"] and a["minute"] == b["minute"]
    peak = max(rows, key=lambda r:r["server_p99"])
    assert peak["minute"] == 52 and peak["slow"] == 23
    selected = [r for r in data["billing"]["tail"] if r["minute"] == peak["minute"]]
    assert len(selected) == peak["slow"]
    assert sum(r["queue_ms"] > 1000 for r in selected) == 8
    assert sum(r["lock_us"] > 500000 for r in selected) == 10
    assert sum(r["billing_us"] > 500000 for r in selected) == 12
    assert all(r["total_ms"]>=1500 for r in selected)
    assert len(data["samples"]) == 15  # 14 in-run observations and one after the last window.
    return [dict(**r,bill=phases[r["minute"]-1]["billing_p99_us"]/1000) for r in rows[50:53]]


def report():
    base = read("54-saturation")
    with redirect_stdout(io.StringIO()):
        assert not endurance(base)
    assert base["outcomes"] == {"ok":84770,"AssertionError":15}
    final = read("transport-saturation")
    jar, image = final["jarSha256"], final["audit"]["image"]
    assert len(jar) == 64 and image.startswith("sha256:")
    controls = read("transport-controls")
    original = read("transport-natural")
    natural = verify_run(original, jar, image, "legacy", 0, 15)
    assert natural["failed"] == 4 and natural["reasons"] == {"EOF":3, "IO":1}
    assert all(v["elapsedMs"] <= 1 for v in original["audit"]["db"]["examples"])
    results = {}
    for key in ("x","y","a1","b1","c1","d1","d2","c2","b2","a2"):
        i = "xy".index(key) if len(key)==1 else "abcd".index(key[0])
        results[key] = verify_run(controls[key],jar,image,ARMS[i],
                                  4 if len(key)==1 else 0,len(key))
    assert results["x"]["previous"] > 0
    grouped = [summarize([controls[letter+"1"],controls[letter+"2"]]) for letter in "abcd"]
    minutes = len(final["windows"])
    assert minutes >= 60
    outcome = verify_run(final,jar,image,final["audit"]["arm"],0,minutes)
    comparison = summarize([dict(windows=final["windows"][:60],
                                 outcomes=sum((Counter(w["outcomes"]) for w in final["windows"][:60]), Counter()))])
    ramp = read("transport-ramp")
    trial = read("transport-release")
    assert ramp["quotaRestored"] and ramp["recovered"]
    assert ramp["jarSha256"] == trial["jarSha256"] == jar
    assert trial["ticket"]["earlyPromotionBlocked"] and trial["ticket"]["canaryOk"] == 2
    assert trial["ticket"]["scheduledStatus"] == 400 and trial["ticket"]["admission"] == "BLOCKED"
    assert trial["chat"]["ciExitCodes"] == [1,1,0] and trial["chat"]["repeatedLive"] == 3
    assert trial["pinnedWorkflow"] and trial["replayPinned"] and trial["bothReady"]
    assert trial["drain"] == [503,200] and not trial["externalTraffic"]
    assert trial["independentRollbackDrill"] == "TRIPPED then stable, manual STOP"
    assert final["audit"]["arm"] == "reuse" and minutes == 65
    assert final["audit"]["counters"]["OutRsts"] == final["audit"]["counters"]["EstabResets"] == 0
    assert max(w["p99"] for w in final["windows"]) == final["windows"][51]["p99"] == 2518
    tail = timeline(jar, outcome["success"])
    probe, client = probe_results()
    return dict(old=summarize([base]), oldMinutes=windows(base), newMinutes=windows(final),
                natural=natural, final=outcome, firstHour=comparison, groups=grouped, tests=results,
                arm=final["audit"]["arm"], probe=probe, client=client,
                example=controls["x"]["audit"]["db"]["examples"][0],
                hourGate=final["audit"]["gate"], jar=jar, tail=tail)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--refresh-page-data", action="store_true")
    args = ap.parse_args()
    if not __debug__:
        ap.error("Do not disable assertions")
    evidence = report()
    head, section = PAGE.read_text("utf8").split(BEGIN)
    data, tail = section.split(END,1)
    if args.refresh_page_data:
        data = json.dumps(evidence, ensure_ascii=False, separators=(",",":")).replace("<",r"\u003c")
        PAGE.write_text(head+BEGIN+data+END+tail,"utf8",newline="\n")
    assert json.loads(data) == evidence
    print("PASS historical, controls, long run, release and offline page")
    print("Final:", evidence["final"])
    print("Zero-error test:", "PASS" if evidence["hourGate"] else "BLOCKED")


if __name__ == "__main__":
    main()
