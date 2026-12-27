"""Validation and blind review rounds. The private manifest must stay with the coordinator."""
from collections import Counter
import json
import os
from pathlib import Path
import re
import secrets

MAX_BYTES = 32 * 1024 * 1024
RNG = secrets.SystemRandom()


def require(condition, message="数据格式不合法"):
    if not condition:
        raise ValueError(message)


def unique(pairs):
    values = dict(pairs)
    require(len(values) == len(pairs), "JSON 含重复键")
    return values


def load(path):
    path = Path(path)
    require(path.is_file() and path.stat().st_size <= MAX_BYTES, "文件不存在或超过 32 MiB")
    with path.open(encoding="utf-8-sig") as f:
        return json.load(f, object_pairs_hook=unique)


def write(path, obj):
    path = Path(path)
    data = json.dumps(obj, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()
    require(len(data) <= MAX_BYTES, "输出过大，请按业务线分批")
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os,"O_BINARY",0),
                           0o600), "wb") as f:
        f.write(data)


def text(value, limit):
    return isinstance(value, str) and 0 < len(value) <= limit and bool(value.strip())


def identifier(value):
    return isinstance(value,str) and re.fullmatch("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}",value)


def validate(source):
    require(isinstance(source,dict) and set(source)=={"cases"})
    cases = source["cases"]
    require(isinstance(cases,list) and 1 <= len(cases) <= 5000, "题数应为 1–5000")
    seen = set()
    methods = None
    for case in cases:
        require(isinstance(case, dict) and set(case)=={"line","id","question","documents","rankings"})
        require(identifier(case["line"]) and identifier(case["id"]) and text(case["question"],2048))
        key = case["line"],case["id"]
        require(key not in seen,"业务线内题号重复")
        seen.add(key)
        docs, ranks = case["documents"],case["rankings"]
        require(isinstance(docs,dict) and 1<=len(docs)<=100)
        require(all(identifier(k) and text(v,16000) for k,v in docs.items()))
        require(len(set(v.strip() for v in docs.values()))==len(docs),"题内候选正文重复")
        require(isinstance(ranks,dict) and 2<=len(ranks)<=8 and all(identifier(k) for k in ranks))
        methods = methods or set(ranks)
        require(set(ranks)==methods,"每题均须包含相同方案，空结果使用空数组")
        for order in ranks.values():
            require(isinstance(order,list) and all(isinstance(i,str) and i in docs for i in order),
                    "排序含未授权或缺失的候选")
            require(len(set(order))==len(order),"同一方案不能重复返回文档")
    return cases


def packet(cases, subset=None):
    # No shared IDs, line names, ranks or result scores in either reviewer's file.
    groups, mapping = [], {}
    for index, case in enumerate(cases):
        options = []
        for doc, body in case["documents"].items():
            if subset is not None and (index,doc) not in subset:
                continue
            code = secrets.token_hex(16)
            mapping[code] = [index, doc]
            options.append(dict(code=code, body=body))
        if options:
            RNG.shuffle(options)
            groups.append(dict(question=case["question"], options=options))
    RNG.shuffle(groups)
    token = secrets.token_hex(16)
    return dict(packet=token,groups=groups), dict(packet=token,mapping=mapping)


def prepare(source, directory):
    cases = validate(source)
    directory.mkdir(mode=0o700,parents=True,exist_ok=False)
    private = directory/"private"
    private.mkdir(mode=0o700)
    manifest = dict(cases=cases)
    for name in ("a","b"):
        public, manifest[name] = packet(cases)
        write(directory/(name+".json"),public)
    write(private/"manifest.json",manifest)


def read_votes(slot, votes):
    require(isinstance(votes,dict) and set(votes)=={"packet","reviewer","labels"})
    require(identifier(votes["reviewer"]), "评审代号格式错误")
    require(votes["packet"]==slot["packet"],"不属于本轮评审包")
    labels = votes["labels"]
    require(isinstance(labels,dict) and labels.keys()==slot["mapping"].keys(),"评审遗漏或包含额外条目")
    require(all(type(v) is int and v in (0,1,2) for v in labels.values()),"评分须是 0、1 或 2")
    return {tuple(slot["mapping"][code]):value for code,value in labels.items()}


def agreement(left,right):
    a,b = Counter(left.values()), Counter(right.values())
    n = len(left)
    same = sum(left[k]==right[k] for k in left)
    expected = sum(a[i]*b[i] for i in (0,1,2))/(n*n)
    return dict(pairs=n,disagreements=n-same,agreement=round(same/n,5),
                kappa=None if expected==1 else round((same/n-expected)/(1-expected),5))


def reconcile(directory, a, b):
    private = directory/"private"
    manifest = load(private/"manifest.json")
    left,right = read_votes(manifest["a"],a),read_votes(manifest["b"],b)
    people = [v["reviewer"].lower() for v in (a,b)]
    require(len(set(people))==2,"需要两个不同的评审代号")
    disputed = {key for key in left if left[key]!=right[key]}
    decided = [[idx,doc,score] for (idx,doc),score in left.items() if (idx,doc) not in disputed]
    stats = agreement(left,right)
    arb = None
    if disputed:
        public, arb = packet(manifest["cases"],disputed)
        write(directory/"arbitration.json",public)
    write(private/"decisions.json",dict(people=people,decided=decided,arb=arb,stats=stats))
    return stats


def resolve(directory, arbitration=None):
    private = directory/"private"
    manifest = load(private/"manifest.json")
    decisions = load(private/"decisions.json")
    require(bool(decisions["arb"]) == (arbitration is not None),"裁决文件缺失或本轮无需裁决")
    labels = {(idx,doc):score for idx,doc,score in decisions["decided"]}
    if arbitration is not None:
        extra=read_votes(decisions["arb"],arbitration)
        require(arbitration["reviewer"].lower() not in decisions["people"],"裁决须由独立人员完成")
        labels.update(extra)
    cases = validate({"cases":manifest["cases"]})
    require(set(labels)=={(i,doc) for i,c in enumerate(cases) for doc in c["documents"]})
    return cases,labels,decisions["stats"]
