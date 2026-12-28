"""Low-overhead Windows host counters for a local lab. No application identifiers."""
import ctypes
import json
import statistics
import time
from ctypes import wintypes
from pathlib import Path
from argparse import ArgumentParser


class MemoryStatus(ctypes.Structure):
    _fields_ = [("length", wintypes.DWORD), ("load", wintypes.DWORD),
                ("total", ctypes.c_uint64), ("available", ctypes.c_uint64),
                ("unused", ctypes.c_uint64*5)]


def sample():
    kernel=ctypes.windll.kernel32
    ticks=[ctypes.c_uint64() for _ in range(3)]
    memory=MemoryStatus()
    memory.length=ctypes.sizeof(memory)
    if not kernel.GetSystemTimes(*(ctypes.byref(t) for t in ticks)):
        raise ctypes.WinError()
    if not kernel.GlobalMemoryStatusEx(ctypes.byref(memory)):
        raise ctypes.WinError()
    idle,system,user=[t.value for t in ticks]
    return idle,system+user,memory.available//(1024*1024)


def monitor(out):
    idle,total,_=sample()
    start=time.monotonic()
    while True:
        time.sleep(1)
        now=time.monotonic()
        i,t,free=sample()
        if t>total:
            busy=round(100*(1-(i-idle)/(t-total)),2)
            row=dict(epoch=time.time(),busy=busy,availableMiB=free,intervalMs=round(1000*(now-start),2))
            print(json.dumps(row),file=out,flush=True)
        idle,total,start=i,t,now


def summarize(path, epoch):
    groups=[[] for _ in range(60)]
    for line in path.read_text('utf8').splitlines():
        r=json.loads(line)
        m=int((r["epoch"]-epoch)//60)
        if 0<=m<60:
            groups[m].append(r)
    return [dict(minute=m,count=len(g),meanBusy=round(statistics.mean(x["busy"] for x in g),2),
                 peakBusy=max(x["busy"] for x in g),
                 minAvailableMiB=min(x["availableMiB"] for x in g),
                 longestIntervalMs=max(x["intervalMs"] for x in g))
            for m,g in enumerate(groups,1) if g]


if __name__=="__main__":
    cli=ArgumentParser()
    cli.add_argument("output",type=Path)
    with cli.parse_args().output.open("x",encoding="utf8") as stream:
        monitor(stream)
