"""Align a local JDBC SELECT 1 probe and two -Xlog:safepoint:...:utctime JVM logs.
Uses local UTC time, never the timestamps of another machine. Outputs aggregates only.
"""
import argparse
import csv
from datetime import datetime
import json
import math
from pathlib import Path
import re


def instant(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp()


def percentile(values,p):
    return sorted(values)[math.ceil(p*len(values))-1] if values else None


def align(driver,csv_file,logs):
    start=instant(driver["startUtc"])
    windows=driver["windows"]
    ping=[]
    with csv_file.open(encoding="utf-8-sig") as file:
        for row in csv.DictReader(file):
            if row.get("lateMs") is None:
                continue
            ping.append((instant(row["startUtc"])-start,float(row["rttMs"]),float(row["lateMs"])))
    pauses=[]
    for n,path in enumerate(logs):
        seen=0
        for line in path.read_text("utf8").splitlines():
            m=re.search(r"^\[([^\]]+)\].*Total:\s*(\d+) ns",line)
            if m:
                pauses.append((instant(m[1])-start,int(m[2])/1e6,n))
                seen+=1
        if not seen:
            raise ValueError("missing safepoint log")
    result=[]
    prev=0
    for minute,w in enumerate(windows,1):
        end=w["offset"]
        samples=[r for r in ping if prev<=r[0]<end]
        events=[r for r in pauses if prev<=r[0]<end]
        if not samples:
            raise ValueError("missing heartbeat")
        peak=max(samples,key=lambda s:s[1])
        result.append(dict(minute=minute,count=len(samples),medianMs=percentile([r[1] for r in samples],.5),
            p95Ms=percentile([r[1] for r in samples],.95),p99Ms=percentile([r[1] for r in samples],.99),
            peakMs=peak[1],peakAtSec=round(peak[0],3),lateMs=max(r[2] for r in samples),
            jvmMaxMs=[round(max([r[1] for r in events if r[2]==i] or [0]),3) for i in range(2)]))
        prev=end
    return result


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("driver",type=Path)
    parser.add_argument("heartbeat",type=Path)
    parser.add_argument("logs",nargs=2,type=Path)
    parser.add_argument("out",type=Path)
    args=parser.parse_args()
    result=align(json.loads(args.driver.read_text("utf8")),args.heartbeat,args.logs)
    args.out.write_text(json.dumps(result,indent=2)+"\n","utf8")
    print("aligned minutes",len(result),"max heartbeat",max(result,key=lambda x:x["peakMs"]))
