"""Aggregate PG16 billing_waits.sql JSONL using the database's own first-run clock."""
from collections import Counter
from pathlib import Path
import argparse
import json


def aggregate(path, origin, minutes=60):
    if not 1<=minutes<=60:
        raise ValueError('invalid observation length')
    groups=[[] for _ in range(minutes)]
    for line in path.read_text("utf8").splitlines():
        row=json.loads(line)
        seconds=float(row["t"])-origin
        if 0<=seconds<minutes*60:
            groups[int(seconds/60)].append(row)
    windows=[]
    for minute,rows in enumerate(groups,1):
        if not rows:
            raise ValueError(f"no activity samples in minute {minute}")
        counts=Counter()
        for row in rows:
            counts.update(row["events"])
        offsets=[round(float(r["t"])-origin,3) for r in rows]
        windows.append(dict(minute=minute,count=len(rows),events=dict(counts),
            firstSec=offsets[0],lastSec=offsets[-1],
            peak=max(sum(r["events"].values())for r in rows)))
    return windows


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("samples",type=Path)
    parser.add_argument("origin",type=float,help="select extract(epoch from min(created_at)) from cw_run")
    parser.add_argument("output",type=Path)
    args=parser.parse_args()
    args.output.write_text(json.dumps(aggregate(args.samples,args.origin),indent=2)+"\n","utf8")
