"""Synthetic cw54 pair only. PostgreSQL 16, cgroup v2. Never connect to an enterprise DB."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import threading

import rehearsal
from transport_audit import check_pair, measure, sql
from launch_lab import digest, record

# Total ceiling 4 cores including both 0.3 CPU fixtures. Each change is lab-only.
BUDGETS = {"A": (1, 1.4), "B": (.8, 1.8), "C": (.7, 2)}
WATCH = Path(__file__).with_name("billing_watch.sql").read_text("utf8").strip()
SHELL = r"""
set -euo pipefail
psql -XqAt -U cloudweave -v ON_ERROR_STOP=1 | while IFS= read -r line; do
  [[ "$line" =~ ^[0-9] ]] || continue
  printf '%s' "$line"
  while read -r k v; do
    case "$k" in
      usage_usec|nr_periods|nr_throttled|throttled_usec) printf '|%s=%s' "$k" "$v";;
    esac
  done < /sys/fs/cgroup/cpu.stat
  printf '\n'
done
"""
PULSE = b"""
set statement_timeout='2s';
set application_name='cw-tail-pulse';
begin read only;
select pg_advisory_xact_lock(hashtextextended('cw.billing.line-a',0));
select pg_sleep(0.6);
commit;
"""


def validate(docker, image):
    if not __debug__:
        raise RuntimeError("Do not use -O")
    check_pair(docker, image)
    if docker("network", "inspect", "-f", "{{.Internal}}", "cw54-test", show=False) != "true":
        raise ValueError("Requires an isolated network")
    for name in ("cw54-a","cw54-b","cw54-pg"):
        network = docker("inspect", "-f", "{{.HostConfig.NetworkMode}}", name, show=False)
        if network != "cw54-test":
            raise ValueError("Unexpected database or replica network")
    for name in ("cw54-a-fixture","cw54-b-fixture"):
        if docker("inspect", "-f", "{{.HostConfig.NanoCpus}}", name, show=False) != "300000000":
            raise ValueError("Unexpected fixture CPU ceiling")
    if sql(docker, "select current_setting('track_wal_io_timing'),current_setting('fsync'),"
           "current_setting('synchronous_commit')") != "on|on|on":
        raise ValueError("Require CW_LAB_WAL_TIMING=1, fsync and synchronous commit")


def budget(docker, arm):
    app, pg = BUDGETS[arm]
    targets = {"cw54-a": app, "cw54-b": app, "cw54-pg": pg}

    def current(name):
        return int(docker("inspect", "-f", "{{.HostConfig.NanoCpus}}", name, show=False)) / 1e9

    # Lower before raising so the experiment never exceeds its total ceiling.
    for name in sorted(targets, key=lambda name: targets[name] - current(name)):
        if current(name) != targets[name]:
            docker("update", "--cpus", str(targets[name]), name, show=False)
            assert current(name) == targets[name]


def sample(docker, count):
    request = (WATCH + f"\n\\watch interval=0.1 count={count}\n").encode()
    lines = docker("exec", "-i", "cw54-pg", "bash", "-c", SHELL, data=request, show=False)
    if len(lines.splitlines()) != count:
        raise ValueError("Missing database samples")
    return lines


def watch(docker, path, done):
    # Save each block separately so network interruption is visible and costs at most one block.
    with path.open("x", encoding="ascii", newline="\n") as f:
        while not done.is_set():
            f.write(sample(docker, 150) + "\n")
            f.flush()


def inject(docker, done):
    for delay in (12, 14, 14):
        if done.wait(delay):
            raise RuntimeError("Load ended early")
        docker("exec", "-i", "cw54-pg", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
               "-U", "cloudweave", data=PULSE, show=False)


def experiment(docker, image, manifest, jar, dest, arm, minutes, pulse):
    validate(docker, image)
    samples = dest.with_suffix(".watch")
    if digest(jar) != json.loads(manifest.read_text("utf8"))["jar"]:
        raise ValueError("Ramp JAR mismatch")
    if (dest.suffix != ".json" or not dest.parent.is_dir() or dest.with_suffix(".db.json").exists()
            or dest.exists() or dest.with_suffix(".raw.json").exists() or samples.exists()
            or not 1 <= minutes <= 120 or (pulse and minutes != 1)):
        raise ValueError("Use new paths, 1-120 minutes, exactly one for the control")
    budget(docker, arm)
    done = threading.Event()
    with ThreadPoolExecutor(max_workers=2) as pool:
        observer = pool.submit(watch, docker, samples, done)
        control = pool.submit(inject, docker, done) if pulse else None
        try:
            ok = measure(docker, image, manifest, jar, dest, minutes)
        finally:
            done.set()
        observer.result()
        if control:
            control.result()
    if not ok:
        raise RuntimeError("Transport gate failed")
    extract(docker, dest, arm, pulse)

def extract(docker, dest, arm, pulse):
    """Dedicated pair only. No concurrent traffic or other smartload caller is allowed."""
    capture = json.loads(dest.read_text("utf8"))
    n = capture["summary"]["success"]
    assert isinstance(n, int) and n > 0 and capture["synthetic"] and capture["audit"]["gate"]
    query = f"""
    with runs as materialized (
        select id,created_at,started_at,finished_at,worker_metrics m,status,answer,seq
          from cw_run where agent_key like 'smartload-%' and project='line-a'
         order by created_at desc,id desc limit {n}
    ), times as materialized (
        select floor(extract(epoch from created_at)*1000)::bigint as start_ms,
               ceil(extract(epoch from finished_at)*1000)::bigint as end_ms,
               round(extract(epoch from started_at-created_at)*1000,2) as queue_ms,
               round(extract(epoch from finished_at-started_at)*1000,2) as work_ms,
               round(extract(epoch from finished_at-created_at)*1000,2) as total_ms,
               (m->>'maxBillingUs')::bigint as bill_us,
               (m->>'peakIsReserve')::int as reserve,
               (m->>'peakLockUs')::bigint as lock_us,
               (m->>'peakServerUs')::bigint as db_us,
               (m->>'peakFinishUs')::bigint as finish_us,
               (m->>'maxAcquireUs')::bigint as borrow_us,
               (m->>'gcMs')::bigint as gc_ms,
               greatest((m->>'reservePeakLockUs')::bigint,(m->>'settlePeakLockUs')::bigint) as any_lock_us
          from runs
    ), buckets as (
        select *, 1+floor((end_ms-min(start_ms) over())/60000)::int as minute from times
    ), stats as (
        select coalesce(minute,0) as minute,count(*) as n,
               count(lock_us+reserve+db_us) as paired,
               count(*) filter(where total_ms>=1500) as slow,
               count(*) filter(where queue_ms>=500) as queued,
               count(*) filter(where any_lock_us>=500000) as lock_tail,
               count(*) filter(where bill_us>=500000) as bill_tail,
               percentile_disc(.99) within group(order by queue_ms) as queue_p99,
               percentile_disc(.99) within group(order by work_ms) as work_p99,
               percentile_disc(.99) within group(order by total_ms) as server_p99,
               percentile_disc(.99) within group(order by bill_us) as bill_p99_us,
               percentile_disc(.99) within group(order by any_lock_us) as lock_p99_us,
               max(total_ms) as server_max, max(any_lock_us) as lock_max_us
          from buckets group by grouping sets((),(minute))
    ) select json_build_object(
        'invalid',(select count(*) from runs where status is distinct from 'completed'
                     or answer is distinct from 'OK [1]' or started_at is null or finished_at is null),
        'eventMismatch',(select count(*) from runs r cross join lateral (
            select count(*) events,min(seq) first,max(seq) filter(where kind='run.completed') last,
                   count(*) filter(where kind='run.completed') terminals from cw_event where run_id=r.id
        ) e where e.events<>r.seq or first<>1 or terminals<>1 or last<>r.seq),
        'start',(select min(start_ms) from times),'end',(select max(end_ms) from times),
        'minutes',(select json_agg(s order by minute) from stats s),
        'samples',(select json_agg(t order by total_ms desc,start_ms) from (
            select *,row_number() over(order by total_ms desc,start_ms) as rank from times
        ) t where rank<=20 or total_ms>=1500 or any_lock_us>=500000 or bill_us>=500000))
    """
    report = json.loads(sql(docker, query))
    total = report["minutes"].pop(0)
    assert report["invalid"] == report["eventMismatch"] == 0
    assert total["paired"] == total["n"] == n
    assert abs((report["end"]-report["start"])/1000-capture["windows"][-1]["offset"]) < 5
    report.update(total=total, arm=arm, pulse=pulse, jar=capture["jarSha256"])
    record(dest.with_suffix(".db.json"), report)
    print("Database", total, flush=True)

if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("image")
    cli.add_argument("manifest", type=Path)
    cli.add_argument("jar", type=Path)
    cli.add_argument("dest", type=Path, help="fresh capture path on local disk, outside the repo")
    cli.add_argument("--minutes", type=int, default=2)
    cli.add_argument("--arm", choices=list(BUDGETS), default="A")
    cli.add_argument("--pulse", action="store_true", help="positive control only, requires --minutes 1")
    args = cli.parse_args()
    experiment(rehearsal.docker, args.image, args.manifest, args.jar,
               args.dest, args.arm, args.minutes, args.pulse)
