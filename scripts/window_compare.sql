-- psql -XqAt -v ON_ERROR_STOP=1 -f scripts/window_compare.sql
-- Isolated v18+ database only. Same two ledger tables, same project and boundary for all arms.
begin;
set local statement_timeout='120s';
create temporary table samples(volume int, step int, method text, micros bigint, rpm bigint, tpm bigint)
on commit drop;
do $lab$
declare
    anchor timestamptz := date_trunc('second',clock_timestamp());
    tenant varchar := 'lab-'||gen_random_uuid();
    boundary timestamptz;
    started timestamptz;
    history int := coalesce(nullif(current_setting('cw20.history',true),''),'0')::int;
    n int;
    variant text;
    req bigint;
    tok bigint;
    req_detail bigint;
    tok_detail bigint;
    expected_req bigint;
    expected_tok bigint;
    elapsed bigint;
begin
    if current_database() not in ('cw20_build','cw20_build2') then
        raise exception 'Use only isolated cw20_build or cw20_build2';
    end if;
    -- Run with SET cw20.history='60000' in the same psql session for the archive arm.
    if history not in (0,60000) then raise exception 'Unexpected history'; end if;
    if history > 0 then
        insert into cw_usage(id,project,origin,model,revision,decision,input_rate,output_rate,
            reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at)
        select gen_random_uuid(),tenant,'TEST','test',1,'ALLOW',0,0,2,8,2,8,0,'RESERVED','PENDING',0,
               anchor-interval '2 hours'-i*interval '1 millisecond'
        from generate_series(1,history) i;
        insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at)
        select id,project,'tester','RUN','ALLOW',1,0,created_at from cw_usage where project=tenant;
    end if;
    foreach n in array array[60,600,6000,18000] loop
        insert into cw_usage(id,project,origin,model,revision,decision,input_rate,output_rate,
            reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at)
        select gen_random_uuid(),tenant,'TEST','test',1,'ALLOW',0,0,2,8,2,8,0,'RESERVED','PENDING',0,
               anchor-interval '61 seconds'*(i::float8/n)
        from generate_series(1,n) i;
        insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at)
        select id,project,'tester','RUN',case when seq%5=0 then 'DENIED' else 'ALLOW' end,1,0,created_at
        from (select id,project,created_at,row_number() over(order by created_at) seq
              from cw_usage where project=tenant and created_at>=anchor-interval '61 seconds') u;
        -- Apply settlement to the original reservation second. Include a second isolated project.
        update cw_usage set output_tokens=1 where project=tenant and created_at>=anchor-interval '61 seconds'
            and extract(second from created_at)::int%2=0;
        insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at)
        values(gen_random_uuid(),tenant||'-other','tester','SEARCH','ALLOW',1,0,anchor);
        analyze cw_admission;
        analyze cw_usage;
        analyze cw_quota_second;
        for round_no in 0..109 loop
            boundary := anchor-interval '60 seconds' +
                (case round_no%11 when 0 then -1 when 1 then 0 when 2 then 1
                 else (round_no*9973)%1000000 end)*interval '1 microsecond';
            for arm in 0..2 loop
                variant := (array['DIRECT','VERIFY','SECOND'])[1+(arm+round_no)%3];
                started := clock_timestamp();
                if variant <> 'SECOND' then
                    select count(*) into req_detail from cw_admission
                        where project=tenant and decision='ALLOW' and created_at>boundary;
                    select coalesce(sum(input_tokens::bigint+output_tokens),0) into tok_detail
                        from cw_usage where project=tenant and created_at>boundary;
                end if;
                if variant = 'DIRECT' then
                    req:=req_detail;
                    tok:=tok_detail;
                else
                    req:=cw_quota_window(tenant,'requests',boundary);
                    tok:=cw_quota_window(tenant,'tokens',boundary);
                    if variant='VERIFY' and (req<>req_detail or tok<>tok_detail) then
                        raise exception 'verification failure for % at %',n,boundary;
                    end if;
                end if;
                elapsed := round(extract(epoch from clock_timestamp()-started)*1000000);
                if arm>0 and (req<>expected_req or tok<>expected_tok) then
                    raise exception 'inconsistent result for % at %',n,boundary;
                end if;
                expected_req := req;
                expected_tok := tok;
                if round_no>=10 then
                    insert into samples values(n,round_no,variant,elapsed,req,tok);
                end if;
            end loop;
        end loop;
        delete from cw_admission where project in (tenant,tenant||'-other') and created_at>=anchor-interval '61 seconds';
        delete from cw_usage where project=tenant and created_at>=anchor-interval '61 seconds';
        delete from cw_quota_second where project in (tenant,tenant||'-other');
    end loop;
end $lab$;
select json_agg(samples order by volume,step,method) from samples;
rollback;
