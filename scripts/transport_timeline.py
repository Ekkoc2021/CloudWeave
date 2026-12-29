"""Isolate completed-run timings in the disposable smartload DB before the release drill."""
import json

from transport_audit import sql


def timeline(docker, capture):
    # No other smartload traffic may be submitted between the preceding batch and this read.
    n = capture["summary"]["success"]
    assert capture["zeroErrors"] and n > 0 and isinstance(n, int)
    cte = f"""
    with runs as materialized (
        select id, created_at, started_at, finished_at, seq, status, answer
          from cw_run where agent_key like 'smartload-%'
         order by created_at desc, id desc limit {n}
    ), timeline as (
        select *, (extract(epoch from finished_at - min(created_at) over())) as sec,
          extract(epoch from started_at-created_at)*1000 as queued,
          extract(epoch from finished_at-started_at)*1000 as work,
          extract(epoch from finished_at-created_at)*1000 as total
          from runs
    ), buckets as (
        select *, 1+floor(sec/60)::int as minute from timeline
    ) """
    def query(text):
        return json.loads(sql(docker,cte+text))

    totals = query("""
      select json_build_object('n', count(*), 'span', round(max(sec),3),
          'invalid',count(*) filter (where status is distinct from 'completed'
             or answer is distinct from 'OK [1]' or started_at is null or finished_at is null),
          'eventMismatch', count(*) filter (where a.events<>r.seq or a.terminals<>1
             or a.last<>r.seq or a.first<>1))
      from buckets r cross join lateral (
          select count(*) events, min(seq) first, max(seq) filter(where kind='run.completed') last,
                 count(*) filter(where kind='run.completed') terminals from cw_event e where e.run_id=r.id
      ) a""")
    assert totals["n"] == n and totals["invalid"] == totals["eventMismatch"] == 0
    assert abs(totals["span"]-capture["windows"][-1]["offset"]) < 5
    distribution = query("""
      select json_agg(t order by minute) from (
          select minute, count(*) as n,
              round(percentile_disc(.99) within group(order by queued),2) as queue_p99,
              round(percentile_disc(.99) within group(order by work),2) as worker_p99,
              round(percentile_disc(.99) within group(order by total),2) as server_p99,
              round(max(total),2) as server_max, count(*) filter(where total>=1500) as slow
          from buckets group by minute
      ) t""")
    slow = query("""
      , slow as (
          select * from buckets order by total desc limit 40
      ), steps as (
          select s.id, s.sec, s.total, s.queued, e.seq, e.kind,
           lag(e.kind,1,'accepted') over w as previous,
           extract(epoch from e.created_at-lag(e.created_at,1,s.created_at) over w)*1000 as gap
          from slow s join cw_event e on s.id=e.run_id
          window w as (partition by s.id order by e.seq)
      ), largest as (
          select distinct on(id) * from steps order by id,gap desc nulls last,seq
      )
      select json_agg(json_build_object('sec',round(sec,3), 'total',round(total,2),
              'queued',round(queued,2),'previous',previous,'kind',kind,'gap',round(gap,2),
              'maxModelMs',a.model_ms, 'maxLockMs',a.lock_ms) order by total desc)
      from largest l cross join lateral (
        select max(elapsed_ms) as model_ms, round(max(lock_us)::numeric/1000,2) as lock_ms
        from cw_usage where run_id=l.id
      ) a""")
    return dict(synthetic=True, jar=capture["jarSha256"], totals=totals,
                serverMinutes=distribution, slowest=slow)


def billing(docker, lower, upper):
    """Inspect only counters in the bounded, server-timed synthetic run."""
    from datetime import datetime
    start = datetime.fromisoformat(lower).isoformat()
    stop = datetime.fromisoformat(upper).isoformat()
    statement = f"""
    with all_rows as (
        select id, worker_metrics m, extract(epoch from finished_at-timestamptz '{start}') as sec,
               extract(epoch from finished_at-created_at)*1000 as total,
               extract(epoch from started_at-created_at)*1000 as queued
          from cw_run where agent_key like 'smartload-%'
           and created_at >= timestamptz '{start}' and finished_at <= timestamptz '{stop}'
    ), phases as (
        select *, 1+floor(sec/60)::int as minute,
               (m->>'maxBillingUs')::int as billing_us,
               greatest((m->>'reservePeakLockUs')::int, (m->>'settlePeakLockUs')::int) as lock_us,
               greatest((m->>'reservePeakExtraUs')::int, (m->>'settlePeakExtraUs')::int) as extra_us,
               greatest((m->>'reserveCommitUs')::int, (m->>'settleCommitUs')::int) as commit_us,
               (m->>'maxAcquireUs')::int as borrow_us, (m->>'gcMs')::int as gc_ms
          from all_rows
    ), summaries as (
        select minute, count(*) as n, count(billing_us) as measured,
          percentile_disc(.99) within group (order by billing_us) as billing_p99_us,
          max(billing_us) as max_billing_us, max(lock_us) as max_lock_us,
          max(extra_us) as max_extra_us, max(commit_us) as max_commit_us,
          max(borrow_us) as max_borrow_us, max(gc_ms) as max_gc_ms
        from phases group by minute
    ), tail as (
        select minute,round(sec,3) as sec,round(queued,2) as queue_ms, round(total,2) as total_ms,
               billing_us, lock_us, extra_us, commit_us, borrow_us,gc_ms
        from phases where total>=1500
    )
    select json_build_object('minutes',(select json_agg(s order by minute) from summaries s),
                             'tail',(select json_agg(t order by sec) from tail t))"""
    return json.loads(sql(docker,statement))


def main():
    """Run before any other smartload request. Only the disposable stage-54 lab is supported."""
    import argparse
    from datetime import datetime
    from pathlib import Path

    import rehearsal
    from launch_lab import record
    from transport_audit import check_pair

    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("capture", type=Path)
    cli.add_argument("output", type=Path)
    args = cli.parse_args()
    if not __debug__ or args.output.exists():
        cli.error("Use a new file and normal Python")
    capture = json.loads(args.capture.read_text("utf8"))
    if not capture["synthetic"] or not capture["audit"]["gate"]:
        cli.error("Requires a completed zero-error synthetic transport capture")
    docker = rehearsal.docker
    check_pair(docker, capture["audit"]["image"])
    data = timeline(docker, capture)
    stamps = sql(docker, f"""select min(created_at),max(finished_at) from
        (select created_at,finished_at from cw_run where agent_key like 'smartload-%'
         order by created_at desc,id desc limit {int(data["totals"]["n"])}) r""")
    start, end = stamps.split("|")
    if abs((datetime.fromisoformat(end)-datetime.fromisoformat(start)).total_seconds()
           - data["totals"]["span"]) > .01:
        raise RuntimeError("The synthetic run set changed during inspection")
    data["billing"] = billing(docker, start, end)
    assert sum(w["n"] for w in data["billing"]["minutes"]) == data["totals"]["n"]
    record(args.output, data)


if __name__ == "__main__":
    main()
