-- Match the V40 per-task state machine. The service receiving this feed owns delivery and escalation.
create table @schema@.cw_work_index (like public.cw_inbox_task including all);
insert into @schema@.cw_work_index select * from public.cw_inbox_task where @category@;
create table @schema@.cw_work_outbox(
    id bigint generated always as identity primary key,
    project varchar(64) not null, ref varchar(80) not null, item jsonb
);
create function @schema@.cw_queue_work() returns trigger language plpgsql as $$
begin
    if tg_op='DELETE' then
        insert into cw_work_outbox(project,ref,item) values(old.project,old.ref,null);
    else
        insert into cw_work_outbox(project,ref,item) values(new.project,new.ref,to_jsonb(new));
    end if;
    return null;
end $$;
create trigger cw_queue_task after insert or update or delete on @schema@.cw_work_index
    for each row execute function @schema@.cw_queue_work();
