-- Diagnostic lab rows are deliberately append-only. Device clock is the PostgreSQL clock.
-- No capture by default. Never depend on commit timestamp tracking for a billing decision.
create table cw_meter_span (
    ticket uuid not null, phase text not null, entered_at timestamptz not null,
    wait_us bigint not null, ready_at timestamptz not null
);

create function cw_change_cost(p varchar, utc_day date, delta bigint)
returns void language plpgsql volatile as $$
begin
    if delta <> 0 then
        insert into cw_daily_cost(project,day,cost_nano) values(p,utc_day,delta)
        on conflict(project,day) do update set cost_nano=cw_daily_cost.cost_nano+excluded.cost_nano;
    end if;
end $$;

-- Ordinary first attempt only. Explicit downgrade remains under Ledger.check.
-- Use V19's lock, read-after-lock boundary and live per-project window mode.
create function cw_reserve_once(p varchar, ticket uuid, task uuid, source text, model_key text,
    i int, o int, fallback text, default_tpm int, capture boolean)
returns table (in_rate bigint, out_rate bigint, utc_day date, amount bigint, denial text,
    downgrade boolean, wait_us bigint, server_us bigint)
language plpgsql volatile as $$
declare
    entered timestamptz := clock_timestamp();
    s record;
    budget bigint;
    rate jsonb;
    allowed boolean;
    ready timestamptz;
begin
    select * into strict s from cw_meter_snapshot(p,fallback);
    wait_us := s.wait_us;
    if s.used < 0 or (coalesce(s.cfg->>'windowMode',fallback)='VERIFY' and s.used is distinct from s.detail) then
        denial := 'WINDOW_MISMATCH';
        return next;
        return;
    end if;
    rate := s.cfg->'prices'->model_key;
    in_rate := coalesce((rate->>'input')::bigint,0);
    out_rate := coalesce((rate->>'output')::bigint,0);
    utc_day := (s.at_time at time zone 'UTC')::date;
    budget := coalesce((s.cfg->>'dailyCents')::bigint,0)*10000000;
    downgrade := coalesce((s.cfg->>'allowDowngrade')::boolean,false);
    amount := i*in_rate + o*out_rate;
    denial := case
      when budget>0 and (in_rate=0 or (o>0 and out_rate=0)) then 'PRICE_MISSING'
      when s.used+i+o>coalesce((s.cfg->>'tpm')::bigint,default_tpm) then 'TPM_LIMIT'
      when budget>0 and coalesce(s.daily,0)+amount>budget then 'COST_LIMIT'
    end;
    allowed := denial is null;
    insert into cw_usage(id,project,run_id,origin,model,revision,decision,input_rate,output_rate,
        reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,
        created_at,db_lock_us)
    values(ticket,p,task,source,model_key,coalesce(s.rev,0),coalesce(denial,'ALLOW'),in_rate,out_rate,
        i,o,case when allowed then i else 0 end,case when allowed then o else 0 end,
        case when allowed then amount else 0 end,case when allowed then 'RESERVED' else 'NONE' end,
        case when allowed then 'PENDING' else 'REJECTED' end,s.wait_us,s.at_time,s.wait_us);
    if allowed then perform cw_change_cost(p,utc_day,amount); end if;
    ready := clock_timestamp();
    server_us := greatest(0,extract(epoch from ready-entered)*1000000)::bigint;
    if capture then insert into cw_meter_span values(ticket,'reserve',entered,s.wait_us,ready); end if;
    return next;
end $$;

-- Updating the reservation and the daily counter in one statement also makes retries harmless.
create function cw_settle_once(p varchar, ticket uuid, i int, o int, actual bigint,
    source text, result text, duration bigint, utc_day date, reserved bigint, capture boolean)
returns table (wait_us bigint, server_us bigint)
language plpgsql volatile as $$
declare
    entered timestamptz := clock_timestamp();
    ready timestamptz;
begin
    perform pg_advisory_xact_lock(hashtextextended('cw.billing.' || p,0));
    wait_us := greatest(0,extract(epoch from clock_timestamp()-entered)*1000000)::bigint;
    update cw_usage set input_tokens=i,output_tokens=o,cost_nano=actual,basis=source,
        outcome=result,elapsed_ms=duration
        where id=ticket and project=p and basis='RESERVED';
    if found then perform cw_change_cost(p,utc_day,actual-reserved); end if;
    ready := clock_timestamp();
    server_us := greatest(0,extract(epoch from ready-entered)*1000000)::bigint;
    if capture then insert into cw_meter_span values(ticket,'settle',entered,wait_us,ready); end if;
    return next;
end $$;
