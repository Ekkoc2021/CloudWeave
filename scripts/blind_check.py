"""Offline rehearsal only. Simulates two raters on historical synthetic telecom results."""
from copy import deepcopy
import json
from pathlib import Path
import tempfile
import sys

from blind.metrics import report
from blind.offline import generate
from blind.rounds import load, prepare, reconcile, read_votes, resolve, validate

SAMPLES = Path(__file__).resolve().parents[1]/"docs/verification/10-samples.json"


def corpus():
    data=load(SAMPLES)
    items={}
    gold={}
    for row in data["samples"]:
        line=row["line"]
        key=line,row["question"]
        if key not in items:
            items[key]=dict(id="q"+str(len(items)),line=line,question=row["question"],
                            documents=data["documents"][line],rankings={})
        case=items[key]
        case["rankings"][row["mode"]]=row["rank"]
        gold[case["id"]]=set(row["gold"])
    return {"cases":list(items.values())},gold


def reject(call,*args):
    try:
        call(*args)
    except ValueError:
        return
    raise AssertionError("Expected validation failure")


def simulate(source,gold,root):
    prepare(source,root)
    manifest=load(root/"private/manifest.json")
    assert manifest["a"]["mapping"].keys().isdisjoint(manifest["b"]["mapping"])
    for name in ("a","b"):
        public=load(root/(name+".json"))
        assert set(public)=={"packet","groups"}
        assert all(set(item)=={"question","options"} for item in public["groups"])
        assert all(set(option)=={"body","code"} for item in public["groups"] for option in item["options"])
        assert len(public["groups"])==20 and len(manifest[name]["mapping"])==160

    def votes(slot,reviewer,drift=False):
        labels={}
        for token,(i,doc) in slot["mapping"].items():
            case=source["cases"][i]
            rating=2 if doc in gold[case["id"]] else 0
            # Deliberate disagreements are fixed by case identity, never by the random display order.
            if drift and i%2==0 and doc==sorted(case["documents"])[0]:
                rating=1
            labels[token]=rating
        return dict(packet=slot["packet"],reviewer=reviewer,labels=labels)

    first=votes(manifest["a"],"A")
    second=votes(manifest["b"],"B",True)
    reject(read_votes,manifest["b"],first)
    reject(read_votes,manifest["a"],dict(first,labels={}))
    reject(reconcile,root,first,dict(second,reviewer="a"))
    invalid=deepcopy(first)
    invalid["labels"][next(iter(invalid["labels"]))]=True
    reject(read_votes,manifest["a"],invalid)
    agreement=reconcile(root,first,second)
    assert agreement["disagreements"]==10 and agreement["agreement"]==0.9375
    reject(resolve,root)
    arbitration=load(root/"private/decisions.json")["arb"]
    reject(resolve,root,votes(arbitration,"B"))
    result=resolve(root,votes(arbitration,"third"))
    summary=report(result,3,.9,.25,2)
    assert report(result,3,.9,.25,10)["total"][next(iter(summary["total"]))]["decision"]=="INSUFFICIENT"
    assert set(summary["lines"])=={"line-a","line-b"}
    assert not any(c["question"] in json.dumps(summary,ensure_ascii=False) for c in source["cases"])
    return summary


def main():
    source,gold=corpus()
    broken=deepcopy(source)
    broken["cases"][0]["rankings"]["VECTOR"]=["unapproved"]
    reject(validate,broken)
    duplicate=deepcopy(source)
    duplicate["cases"].append(duplicate["cases"][0])
    reject(validate,duplicate)
    with tempfile.TemporaryDirectory() as work:
        root=Path(work)
        replay=simulate(source,gold,root/"replay")
        scorecard=load(SAMPLES)["summary"]["all"]
        for key,value in replay["total"].items():
            old=scorecard[key]
            assert abs(old["mrr3"]-value["mrr"])<.00011
            assert old["recall3"]==value["recall"]
            assert old["negatives"]-old["negativeEmpty"]==value["falseReturns"]
        local=deepcopy(source)
        for case in local["cases"]:
            del case["rankings"]
        lexical=simulate(generate(local,2),gold,root/"local")
        print("PASS two lines, anonymous packets, 160 labels, 10 disputes, independent adjudication, leakage and missing-score checks")
        for result in (replay,lexical):
            print({k:(v["recall"],v["falseReturns"],v["decision"]) for k,v in result["total"].items()})
        if "--record" in sys.argv:
            output=dict(fixture="stage10 synthetic telecom, simulated raters only",replay=replay,local=lexical)
            Path("blind18.json").write_text(json.dumps(output,indent=2)+"\n",encoding="utf8")


if __name__=="__main__":
    main()
