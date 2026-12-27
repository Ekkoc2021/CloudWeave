-- Derived, logged counters. Keep original admissions and metering rows authoritative.
-- Flyway runs the entire change in one transaction. Lock writers before taking the baseline.
lock table cw_admission, cw_usage in share row exclusive mode;

create table cw_quota_second (
  project varchar(64) not null,
  metric text not null check(metric in ('requests','tokens')),
  bucket timestamptz not null,
  amount bigint not null,
  primary key(project,metric,bucket)
);
create index cw_quota_second_expiry on cw_quota_second(bucket);

insert into cw_quota_second
select project,'requests',date_trunc('second',created_at),count(*)
from cw_admission where decision='ALLOW' and created_at>=statement_timestamp()-interval '10 minutes'
group by project,3;
insert into cw_quota_second
select project,'tokens',date_trunc('second',created_at),sum(input_tokens::bigint+output_tokens)
from cw_usage where created_at>=statement_timestamp()-interval '10 minutes'
group by project,3;

create function cw_meter_delta(p varchar, m text, instant timestamptz, delta bigint)
returns void language plpgsql as $$
begin
  if delta=0 or instant<statement_timestamp()-interval '10 minutes' then return; end if;
  insert into cw_quota_second(project,metric,bucket,amount)
    values(p,m,date_trunc('second',instant),delta)
    on conflict(project,metric,bucket)
    do update set amount=cw_quota_second.amount+excluded.amount;
end $$;

create function cw_track_admission() returns trigger language plpgsql as $$
begin
  if tg_op<>'INSERT' and old.decision='ALLOW' then
    perform cw_meter_delta(old.project,'requests',old.created_at,-1);
  end if;
  if tg_op<>'DELETE' and new.decision='ALLOW' then
    perform cw_meter_delta(new.project,'requests',new.created_at,1);
  end if;
  return null;
end $$;

create function cw_track_tokens() returns trigger language plpgsql as $$
begin
  -- Settlement adjusts the reservation's original second, not the settlement second.
  if tg_op='UPDATE' and old.project=new.project and old.created_at=new.created_at then
    perform cw_meter_delta(new.project,'tokens',new.created_at,
      new.input_tokens::bigint+new.output_tokens-old.input_tokens-old.output_tokens);
  else
    if tg_op<>'INSERT' then
      perform cw_meter_delta(old.project,'tokens',old.created_at,-old.input_tokens::bigint-old.output_tokens);
    end if;
    if tg_op<>'DELETE' then
      perform cw_meter_delta(new.project,'tokens',new.created_at,new.input_tokens::bigint+new.output_tokens);
    end if;
  end if;
  return null;
end $$;

create trigger cw_count_allowed after insert or delete or update of project,decision,created_at
on cw_admission for each row execute function cw_track_admission();
create trigger cw_count_tokens after insert or delete or update of project,created_at,input_tokens,output_tokens
on cw_usage for each row execute function cw_track_tokens();

create function cw_reset_seconds() returns trigger language plpgsql as $$
begin
  delete from cw_quota_second where metric=tg_argv[0];
  return null;
end $$;
create trigger cw_reset_requests after truncate on cw_admission
for each statement execute function cw_reset_seconds('requests');
create trigger cw_reset_usage after truncate on cw_usage
for each statement execute function cw_reset_seconds('tokens');

-- The sliding lower boundary is exclusive. Re-read its partial second from detail with the
-- same snapshot as the sum. The next second belongs only to the aggregate.
create function cw_quota_window(p varchar, m text, cutoff timestamptz) returns bigint
language sql stable as $$
  -- Inline the boundary so both timestamps can be index conditions, not a join filter.
  with edge as not materialized (select date_trunc('second',cutoff)+interval '1 second' as right_edge)
  select (select coalesce(sum(amount),0) from cw_quota_second,edge
          where project=p and metric=m and bucket>=edge.right_edge)
    + case when m='requests' then
        (select count(*) from cw_admission,edge
          where project=p and decision='ALLOW' and created_at>cutoff and created_at<edge.right_edge)
      else
        (select coalesce(sum(input_tokens::bigint+output_tokens),0) from cw_usage,edge
          where project=p and created_at>cutoff and created_at<edge.right_edge)
      end
$$;
