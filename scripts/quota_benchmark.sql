-- psql -XqAt -v ON_ERROR_STOP=1 -f scripts/quota_benchmark.sql (isolated V18 test DB only)
-- Timings cover the two moving-minute lookups together, excluding QPS, writes and lock waits.
begin;
set local statement_timeout='90s';
create temporary table samples(volume int, method text, micros double precision) on commit drop;
do $$
declare
  anchor timestamptz := date_trunc('second',clock_timestamp());
  key varchar := 'bench-'||gen_random_uuid();
  boundary timestamptz;
  started timestamptz;
  n int;
  variant text;
  rpm bigint;
  tpm bigint;
  target_rpm bigint;
  target_tpm bigint;
begin
  if current_database() not like 'cw18\_%' escape '\' then
    raise exception 'Use an isolated cw18_ test database';
  end if;
  foreach n in array array[60,600,6000] loop
    insert into cw_usage(id,project,origin,model,revision,decision,input_rate,output_rate,
       reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at)
    select gen_random_uuid(),key,'TEST','test',1,'ALLOW',0,0,2,3,2,i%5,0,'RESERVED','PENDING',0,
      anchor - interval '60 seconds' * (i::float8/n) from generate_series(1,n) i;
    insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at)
    select id,project,'owner','RUN',case when output_tokens=0 then 'DENIED' else 'ALLOW' end,
      1,0,created_at from cw_usage where project=key;

    analyze cw_admission;
    analyze cw_usage;
    analyze cw_quota_second;
    for step in 0..109 loop
      boundary:=anchor-interval '60 seconds'+(step*17777)*interval '1 microsecond';
      for arm in 0..1 loop
        variant:=case when (arm+step)%2=0 then 'DIRECT' else 'SECOND' end;
        started:=clock_timestamp();
        if variant='DIRECT' then
          select count(*) into rpm from cw_admission
            where project=key and decision='ALLOW' and created_at>boundary;
          select coalesce(sum(input_tokens::bigint+output_tokens),0) into tpm from cw_usage
            where project=key and created_at>boundary;
        else
          rpm:=cw_quota_window(key,'requests',boundary);
          tpm:=cw_quota_window(key,'tokens',boundary);
        end if;
        if step>=10 then
          insert into samples values(n,variant,extract(epoch from clock_timestamp()-started)*1000000);
        end if;
        if arm=1 and (rpm<>target_rpm or tpm<>target_tpm) then
          raise exception 'mismatch on volume %, step %',n,step;
        end if;
        target_rpm:=rpm;
        target_tpm:=tpm;
      end loop;
    end loop;
    delete from cw_admission where project=key;
    delete from cw_usage where project=key;
    delete from cw_quota_second where project=key;
  end loop;
end $$;
select json_agg(b order by volume, method) from (
  select volume,method,count(*) as measurements,
    percentile_disc(0.5) within group(order by micros) as p50_us,
    percentile_disc(0.95) within group(order by micros) as p95_us
  from samples group by volume,method
) b;
rollback;
