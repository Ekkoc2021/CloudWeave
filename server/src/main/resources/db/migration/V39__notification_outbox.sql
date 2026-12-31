-- One insert is the private message and its optional durable delivery intent.
-- No message text, request payload, endpoint credential or response body is stored.
create table cw_notification (
    id bigint generated always as identity (maxvalue 9007199254740991) primary key,
    event_id uuid not null default gen_random_uuid() unique,
    project varchar(64) not null,
    recipient varchar(64) not null,
    kind varchar(32) not null,
    ref varchar(80) not null,
    dedup varchar(220) not null,
    created_at timestamptz not null default clock_timestamp(),
    read_at timestamptz,
    state varchar(16) not null check (state in ('LOCAL','PENDING','SENDING','DELIVERED','DEAD','SKIPPED')),
    destination varchar(64),
    available_at timestamptz not null default clock_timestamp(),
    attempts integer not null default 0 check (attempts >= 0),
    cycle_attempts integer not null default 0 check (cycle_attempts between 0 and attempts),
    last_error varchar(32),
    finished_at timestamptz,
    unique (project, recipient, kind, ref, dedup),
    check ((destination is null) = (state='LOCAL')),
    check ((finished_at is not null) = (state in ('DELIVERED','DEAD','SKIPPED')))
);
create index cw_message_recipient on cw_notification (project,recipient,id desc);
create index cw_message_unread on cw_notification (project,recipient,id desc) where read_at is null;
create index cw_message_due on cw_notification (available_at,id) where state in ('PENDING','SENDING');
create index cw_message_pending on cw_notification(project) where state in ('PENDING','SENDING');
create index cw_message_failures on cw_notification (project,finished_at desc,id desc) where state='DEAD';
create index cw_message_retention on cw_notification (created_at,id);
