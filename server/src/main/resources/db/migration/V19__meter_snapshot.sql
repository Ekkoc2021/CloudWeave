-- PostgreSQL READ COMMITTED takes a fresh snapshot per statement inside a VOLATILE
-- function. In particular the rule read must not share the lock statement's snapshot.
create function cw_meter_snapshot(p varchar, fallback text)
returns table (rev bigint, cfg jsonb, at_time timestamptz, used bigint, detail bigint,
               daily bigint, wait_us bigint)
language plpgsql volatile as $$
declare
    before_lock timestamptz := clock_timestamp();
    mode text;
begin
    perform pg_advisory_xact_lock(hashtextextended('cw.billing.' || p,0));
    wait_us := greatest(0, extract(epoch from clock_timestamp()-before_lock)*1000000)::bigint;
    select v.revision, v.config into rev,cfg
      from cw_resource r join cw_resource_version v using(project,kind,resource_key,revision)
      where r.project=p and r.kind='QUOTA' and r.resource_key='project';
    mode := coalesce(cfg->>'windowMode',fallback);
    at_time := clock_timestamp();
    if mode in ('DIRECT','VERIFY') then
        select coalesce(sum(input_tokens::bigint+output_tokens),0) into detail
          from cw_usage where project=p and created_at>at_time-interval '60 seconds';
    end if;
    used := case when mode='DIRECT' then detail
                else cw_quota_window(p,'tokens',at_time-interval '60 seconds') end;
    if (cfg->>'dailyCents')::bigint > 0 then
        select cost_nano into daily from cw_daily_cost where project=p
            and day=(at_time at time zone 'UTC')::date;
    end if;
    return next;
end $$;

-- Keep settlement idempotent under the very same project billing lock.
create function cw_meter_settle(p varchar, ticket uuid, i int, o int, cost bigint,
        source text, result text, duration bigint)
returns int language plpgsql volatile as $$
begin
    perform pg_advisory_xact_lock(hashtextextended('cw.billing.' || p,0));
    update cw_usage set input_tokens=i,output_tokens=o,cost_nano=cost,basis=source,
        outcome=result,elapsed_ms=duration
        where id=ticket and project=p and basis='RESERVED';
    return found::int;
end $$;

alter table cw_run add column worker_metrics jsonb;
alter table cw_usage add column db_lock_us bigint;
