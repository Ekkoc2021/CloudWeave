-- Dedicated synthetic lab. No payloads, object IDs, error stacks, run IDs, or actors.
begin transaction isolation level repeatable read read only;
with root as (select min(created_at) as origin from cw_run), failures as (
    select round(extract(epoch from created_at-origin),3) as start_sec,
           round(extract(epoch from finished_at-origin),3) as end_sec,
           status,error->>'code' as code,seq,
           (select string_agg(kind,',' order by seq) from cw_event where run_id=r.id) events,
           (select json_agg(json_build_object('origin',u.origin,'outcome',u.outcome,'decision',u.decision,
                    'basis',u.basis,'ms',u.elapsed_ms) order by u.created_at) from cw_usage u where u.run_id=r.id) charges
    from cw_run r cross join root
    where r.status in ('failed','cancelled')
    order by created_at limit 200
)
select coalesce(json_agg(failures),'[]'::json) from failures;
commit;
