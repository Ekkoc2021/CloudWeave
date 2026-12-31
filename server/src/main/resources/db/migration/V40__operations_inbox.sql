-- Notification routing is independent of the authority to approve.
create table cw_duty_policy (
    project varchar(64) primary key references cw_space_project(project),
    version bigint not null default 1,
    enabled boolean not null,
    primary_user varchar(48) references cw_account(username),
    backup_user varchar(48) references cw_account(username),
    cooldown_seconds int not null check (cooldown_seconds between 5 and 3600),
    max_reminders int not null check (max_reminders between 1 and 10),
    warn_seconds int not null check (warn_seconds between 1 and 86400),
    escalate_seconds int not null check (escalate_seconds between 1 and 86400 and escalate_seconds < warn_seconds),
    handover_minutes int not null check (handover_minutes between 1 and 1440),
    mcp_sla_minutes int not null check (mcp_sla_minutes between 1 and 10080),
    pending_user varchar(48) references cw_account(username),
    pending_until timestamptz,
    pending_reason varchar(200),
    pending_by varchar(128),
    handover_id uuid,
    check (primary_user <> backup_user),
    check (not enabled or primary_user is not null)
);
create index cw_duty_handover_due on cw_duty_policy(pending_until) where pending_user is not null;
create table cw_duty_log (
    id bigint generated always as identity primary key,
    project varchar(64) not null, actor varchar(128) not null, action varchar(32) not null,
    version bigint not null, primary_user varchar(48), backup_user varchar(48),
    reason varchar(200) not null, created_at timestamptz not null default clock_timestamp(),
    unique(project,version)
);
-- Minimal derived work index. Never a source of authorization or a copy of business inputs.
-- Trigger updates roll back with the originating transition, including non-HTTP workers.
create table cw_inbox_task (
    project varchar(64) not null, ref varchar(80) not null,
    cycle uuid not null default gen_random_uuid(),
    requester varchar(128) not null, client varchar(64), title varchar(128) not null,
    opened_at timestamptz not null, due_at timestamptz, state varchar(24) not null,
    deployment bigint, next_at timestamptz default clock_timestamp(),
    notified boolean not null default false, warned boolean not null default false,
    escalated boolean not null default false, expired boolean not null default false,
    reminders int not null default 0, last_reminder timestamptz,
    primary key(project,ref)
);
create index cw_inbox_owner on cw_inbox_task(project,requester,opened_at desc);
create index cw_inbox_due on cw_inbox_task(project,next_at) where next_at is not null;
create index cw_inbox_mcp on cw_inbox_task(project,state) where ref like 'MCP:%';

create function cw_index_tool_task() returns trigger language plpgsql as $$
begin
    if tg_op='DELETE' then
        delete from cw_inbox_task where project=old.project and ref='TOOL:'||old.id;
    elsif tg_op='INSERT' then
        insert into cw_inbox_task(project,ref,requester,client,title,opened_at,due_at,state,deployment)
        values(new.project,'TOOL:'||new.id,new.requester,new.client,new.agent_key,new.created_at,
               new.expires_at,new.state,new.deployment_version);
    else
        update cw_inbox_task set state=new.state,next_at=clock_timestamp(),
            notified=case when new.state='PENDING' then false else notified end
        where project=new.project and ref='TOOL:'||new.id;
    end if;
    return null;
end $$;
create trigger cw_tool_work after insert or delete or update of state,version on cw_invocation
    for each row execute function cw_index_tool_task();

create function cw_index_flow_task() returns trigger language plpgsql as $$
begin
    if tg_op='DELETE' then
        delete from cw_inbox_task where project=old.project and ref='FLOW:'||old.id;
    elsif new.erased_at is not null then
        delete from cw_inbox_task where project=new.project and ref='FLOW:'||new.id;
    elsif new.status='APPROVAL' and (tg_op='INSERT' or old.status<>'APPROVAL') then
        -- A second human node in one flow is a new approval cycle.
        delete from cw_inbox_task where project=new.project and ref='FLOW:'||new.id;
        insert into cw_inbox_task(project,ref,requester,client,title,opened_at,due_at,state)
        values(new.project,'FLOW:'||new.id,new.actor,new.client,new.flow_key,new.changed_at,
               least(new.due_at,new.approval_until),'PENDING');
    elsif tg_op='UPDATE' and old.status='APPROVAL' then
        update cw_inbox_task set state=case new.status when 'APPROVAL' then 'PENDING'
            when 'READY' then 'APPROVED' else new.status end,
            due_at=case when new.status='APPROVAL' then least(new.due_at,new.approval_until) else due_at end,
            next_at=clock_timestamp() where project=new.project and ref='FLOW:'||new.id;
    end if;
    return null;
end $$;
create trigger cw_flow_work after insert or delete or update of status,approval_until,erased_at on cw_flow
    for each row execute function cw_index_flow_task();

create function cw_index_mcp_task() returns trigger language plpgsql as $$
begin
    if tg_op='DELETE' then
        delete from cw_inbox_task where project=old.project and ref='MCP:'||old.alias;
    elsif tg_op='INSERT' then
        insert into cw_inbox_task(project,ref,requester,title,opened_at,state)
        values(new.project,'MCP:'||new.alias,new.submitted_by,new.alias,new.created_at,new.status);
    else
        update cw_inbox_task set state=new.status,next_at=clock_timestamp()
          where project=new.project and ref='MCP:'||new.alias;
    end if;
    return null;
end $$;
create trigger cw_mcp_work after insert or delete or update of status on cw_mcp_registration
    for each row execute function cw_index_mcp_task();

-- Resume outstanding reviews on upgrade without sending historical result messages.
insert into cw_inbox_task(project,ref,requester,client,title,opened_at,due_at,state,deployment,next_at)
 select project,'TOOL:'||id,requester,client,agent_key,created_at,expires_at,state,deployment_version,
 case when state='PENDING' and expires_at>now() then now() end from cw_invocation;
insert into cw_inbox_task(project,ref,requester,client,title,opened_at,due_at,state)
 select project,'FLOW:'||id,actor,client,flow_key,changed_at,least(due_at,approval_until),'PENDING'
 from cw_flow where status='APPROVAL' and erased_at is null;
insert into cw_inbox_task(project,ref,requester,title,opened_at,state,next_at)
 select project,'MCP:'||alias,submitted_by,alias,created_at,status,case when status='PENDING' then now() end
 from cw_mcp_registration;
