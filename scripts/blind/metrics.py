"""Pure scoring on a completed adjudication. No candidate or query text in the report."""
from math import log2
from statistics import mean

from .rounds import require


def dcg(grades):
    return sum((2**grade-1)/log2(pos+2) for pos,grade in enumerate(grades))


def average(values):
    return mean(values) if values else None


def measure(ids, cases, labels, method, k):
    first, recall, rr, ndcg, false_returns = [], [], [], [], []
    for i in ids:
        c = cases[i]
        originals = [labels[i,key] for key in c["documents"]]
        grades = [labels[i,key] for key in c["rankings"][method][:k]]
        targets = originals.count(2)
        if not targets:
            false_returns.append(int(bool(grades)))
            continue
        first.append(int(grades[:1]==[2]))
        recall.append(grades.count(2)/targets)
        rr.append(1/(grades.index(2)+1) if 2 in grades else 0)
        ndcg.append(dcg(grades)/dcg(sorted(originals,reverse=True)[:k]))
    return dict(positives=len(first),negatives=len(false_returns),hit1=average(first),
                recall=average(recall),mrr=average(rr),ndcg=average(ndcg),
                falseReturns=sum(false_returns),falseRate=average(false_returns))


def report(resolved, k=3, min_recall=None, max_false=None, min_each=1):
    cases, labels, agreement = resolved
    require(type(k) is int and 1<=k<=20 and min_each>=1,"K 应为 1–20，分组最小样本数必须为正数")
    require((min_recall is None)==(max_false is None),"须同时提供召回与误取门槛")
    if min_recall is not None:
        require(0<=min_recall<=1 and 0<=max_false<=1,"门槛应在 0–1 之间")

    def summarize(ids):
        scores={}
        for name in sorted(cases[0]["rankings"]):
            m=measure(ids,cases,labels,name,k)
            if min_recall is None:
                m["decision"]="UNSET"
            elif min(m["positives"],m["negatives"])<min_each:
                m["decision"]="INSUFFICIENT"
            else:
                m["decision"]="PASS" if m["recall"]>=min_recall and m["falseRate"]<=max_false else "FAIL"
            # Compare unrounded values at the boundary. Round only the human-readable report.
            scores[name]={field:round(value,5) if type(value) is float else value for field,value in m.items()}
        return scores
    groups={}
    for i,c in enumerate(cases):
        groups.setdefault(c["line"],[]).append(i)
    lines={name:summarize(rows) for name,rows in sorted(groups.items())}
    total=summarize(list(range(len(cases))))
    # A good aggregate must never override a failing or missing pilot line.
    for name,m in total.items():
        if m["decision"]=="PASS" and any(line[name]["decision"]!="PASS" for line in lines.values()):
            m["decision"]="REVIEW_LINES"
    return dict(k=k,cases=len(cases),agreement=agreement,
                thresholds=dict(minRecall=min_recall,maxFalse=max_false,minEach=min_each),
                total=total,lines=lines)
