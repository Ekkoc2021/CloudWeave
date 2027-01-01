-- The boundary second uses details, later complete seconds use the local counter.
create or replace function public.cw_quota_window(p varchar, m text, cutoff timestamptz)
returns bigint language plpgsql stable as $$
declare
    edge timestamptz := date_trunc('second',cutoff) + interval '1 second';
    result bigint;
begin
    if m is distinct from '@metric@' then
        raise exception 'metric belongs to another service' using errcode='22023';
    end if;
    select (select coalesce(sum(amount),0) from @counter@ where project=p and metric=m and bucket>=edge)
         + (select @detail@ project=p and created_at>cutoff and created_at<edge)
    into result;
    return result;
end $$;
