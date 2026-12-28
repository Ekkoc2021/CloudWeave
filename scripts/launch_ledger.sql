-- Run after draining the final isolated lab. Counters include earlier negative tests.
begin transaction isolation level repeatable read read only;
with frames as (
  select run_id, count(*) n, min(seq) lo, max(seq) hi,
      count(*) filter (where kind in ('run.completed','run.failed','run.cancelled')) terminals
  from cw_event group by run_id
)
select json_build_object(
 'runs', count(*),
 'events', coalesce(sum(f.n),0),
 'pending', count(*) filter(where status in ('queued','running')),
 'failures', count(*) filter(where status='failed'),
 'badSequence', count(*) filter(where f.lo is distinct from 1 or f.hi<>f.n or f.terminals<>1),
 'charges',(select count(*) from cw_usage),
 'unsettled',(select count(*) from cw_usage where basis='RESERVED' or outcome='PENDING'),
 'deadlocks',(select deadlocks from pg_stat_database where datname=current_database())
)
from cw_run r left join frames f on r.id=f.run_id;
commit;
