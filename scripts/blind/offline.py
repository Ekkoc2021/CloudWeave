"""Small, fully local reference rankers when an approved pilot has no recorded search output."""
from collections import Counter
from math import log, sqrt
import re

from .rounds import require, text

WORD = re.compile(r"[a-z0-9]+|[\u3400-\u4dbf\u4e00-\u9fff]+")


def terms(value):
    for part in WORD.findall(value.lower()):
        if part.isascii():
            if len(part)<=64:
                yield part
        elif len(part)==1:
            yield part
        else:
            for i in range(len(part)-1):
                yield part[i:i+2]


def rank(question, docs, minimum):
    tokens=set(terms(question))
    counts={key:Counter(terms(body)) for key,body in docs.items()}
    frequency=Counter(term for c in counts.values() for term in c)
    n=len(counts)
    avg=sum(sum(c.values()) for c in counts.values())/n or 1
    scores={"OVERLAP":{},"BM25":{},"BM25_STRICT":{}}
    for key,c in counts.items():
        shared=tokens.intersection(c)
        if not shared:
            continue
        scores["OVERLAP"][key]=len(shared)/sqrt(len(tokens)*len(c))
        length=sum(c.values())/avg
        value=sum(log(1+(n-frequency[t]+0.5)/(frequency[t]+0.5))*
                  (2.2*c[t])/(c[t]+1.2*(0.25+0.75*length)) for t in sorted(shared))
        scores["BM25"][key]=value
        if len(shared)>=minimum:
            scores["BM25_STRICT"][key]=value
    return {name:sorted(values,key=lambda key:(-values[key],key)) for name,values in scores.items()}


def generate(source,minimum):
    require(type(minimum) is int and 1<=minimum<=8)
    require(isinstance(source,dict) and set(source)=={"cases"} and isinstance(source["cases"],list))
    require(1<=len(source["cases"])<=5000)
    for case in source["cases"]:
        require(isinstance(case,dict) and set(case)=={"line","id","question","documents"})
        docs=case["documents"]
        require(text(case["question"],2048) and isinstance(docs,dict) and 1<=len(docs)<=100)
        require(all(text(v,16000) for v in docs.values()))
        case["rankings"]=rank(case["question"],docs,minimum)
    return source
