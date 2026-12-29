"""Recheck slow-run time shares before any later load. Dedicated cw54 pair only."""
import argparse
import json
from pathlib import Path

from billing_lab import validate
from launch_lab import record
from transport_audit import sql
import rehearsal


def inspect(docker, capture_path, output):
    capture = json.loads(capture_path.read_text("utf8"))
    extract = json.loads(capture_path.with_suffix(".db.json").read_text("utf8"))
    assert capture["synthetic"] and capture["audit"]["gate"] and not extract["pulse"]
    assert extract["jar"] == capture["jarSha256"]
    validate(docker,capture["audit"]["image"])
    n = capture["summary"]["success"]
    assert isinstance(n,int) and n == extract["total"]["paired"]
    query = f"""
      with recent as materialized (
        select created_at,started_at,finished_at,worker_metrics m
          from cw_run where project='line-a' and agent_key like 'smartload-%'
         order by created_at desc,id desc limit {n}
      ), spans as materialized (
        select floor(extract(epoch from created_at)*1000)::bigint lo,
               ceil(extract(epoch from finished_at)*1000)::bigint hi,
               extract(epoch from started_at-created_at)*1000 as queue_ms,
               extract(epoch from finished_at-created_at)*1000 as total_ms,
               (m->>'billingUs')::numeric/1000 as bill_ms,
               ((m->>'reserveLockUs')::numeric+(m->>'settleLockUs')::numeric)/1000 as lock_ms,
               (m->>'maxAcquireUs')::numeric/1000 as borrow_ms,
               (m->>'gcMs')::numeric as gc_ms
          from recent
      ), windows as (
        select *,1+floor((hi-min(lo) over())/60000)::int as minute,
               round(total_ms,2)>=1500 slow from spans
      ), stats as (
        select coalesce(minute,0) as minute,slow,count(*) n,
               count(bill_ms+lock_ms+queue_ms+borrow_ms+gc_ms) measured,
               count(*) filter(where queue_ms>=1000) queue_1s,
               count(*) filter(where lock_ms>=500) lock_half,
               count(*) filter(where queue_ms>=1000 and lock_ms>=500) as "overlaps",
               round(sum(total_ms),3) total_ms,round(sum(queue_ms),3) queue_ms,
               round(sum(bill_ms),3) bill_ms,round(sum(lock_ms),3) lock_ms,
               round(max(borrow_ms),3) borrow_max_ms,max(gc_ms) gc_max_ms
          from windows group by grouping sets((slow),(minute,slow))
      ) select json_build_object('start',(select min(lo) from spans),
               'end',(select max(hi) from spans),
               'groups',(select json_agg(s order by minute,slow) from stats s))
    """
    facts = json.loads(sql(docker,query))
    assert all(facts[k]==extract[k] for k in ("start","end"))
    assert all(r["n"] == r["measured"] for r in facts["groups"])
    totals = [r for r in facts["groups"] if r["minute"]==0]
    assert sum(r["n"] for r in totals)==n
    assert sum(r["n"] for r in totals if r["slow"])==extract["total"]["slow"]
    record(output,facts)


if __name__=="__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("capture",type=Path)
    cli.add_argument("output",type=Path)
    args = cli.parse_args()
    inspect(rehearsal.docker,args.capture,args.output)
