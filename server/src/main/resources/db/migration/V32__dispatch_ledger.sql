-- An approval can precede escalation by hours. Measure the current MANUAL interval,
-- including transitions emitted by older workers during a rolling upgrade.
alter table cw_dispatch add column manual_since timestamptz;
create function cw_dispatch_manual_clock() returns trigger language plpgsql as $$
begin
 if new.state <> 'MANUAL' then
  new.manual_since := null;
 elsif tg_op = 'INSERT' or old.state <> 'MANUAL' then
  new.manual_since := clock_timestamp();
 end if;
 return new;
end $$;
create trigger cw_dispatch_manual_clock before insert or update of state on cw_dispatch
 for each row execute function cw_dispatch_manual_clock();

-- Existing MANUAL rows retain NULL. The reader labels their approval-based age as an estimate.
create index cw_dispatch_by_state on cw_dispatch(project,state,approvals_at desc,id desc)
 include(manual_since);
create index cw_dispatch_page on cw_dispatch(project,approvals_at desc,id desc);
drop index cw_dispatch_project;
