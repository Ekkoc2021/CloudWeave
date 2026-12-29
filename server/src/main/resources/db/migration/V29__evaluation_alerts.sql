-- A rule belongs to a single grant epoch. Evidence stays in the original evaluation tables.
create table cw_eval_alert_rule (
    id uuid primary key,
    project text not null, client text not null, actor text not null, auth_until timestamptz,
    baseline uuid not null references cw_eval_job(id), metric text not null,
    min_score double precision not null check (min_score between 0 and 1),
    max_drop double precision not null check (max_drop between 0 and 1),
    quiet_minutes integer not null check (quiet_minutes between 0 and 10080),
    inbox boolean not null, quiet_until timestamptz,
    state text not null check (state in ('ACTIVE','STOPPED','BLOCKED')),
    attempts integer not null default 0 check (attempts between 0 and 3),
    due timestamptz not null default clock_timestamp(),
    created_at timestamptz not null default clock_timestamp()
);
create unique index cw_eval_alert_active on cw_eval_alert_rule(baseline,metric) where state='ACTIVE';
create index cw_eval_alert_due on cw_eval_alert_rule(due,id) where state='ACTIVE';
create index cw_eval_alert_mine on cw_eval_alert_rule(project,client,actor,created_at desc);
create index cw_eval_alert_candidates on cw_eval_job(suite_id,finished_at,id) where status='COMPLETED';

-- Every processed batch, even a healthy one, advances the durable scan ledger.
create table cw_eval_alert_seen (
    rule_id uuid not null references cw_eval_alert_rule(id),
    job_id uuid not null references cw_eval_job(id),
    primary key(rule_id,job_id)
);
create table cw_eval_alert (
    id uuid primary key, rule_id uuid not null, job_id uuid not null,
    baseline_score double precision not null, score double precision,
    reasons text[] not null, failed text[] not null check(cardinality(failed)>0),
    notice boolean not null, opened boolean not null default false,
    suite_id uuid references cw_eval_suite(id), verified_id uuid references cw_eval_job(id),
    state text not null check(state in ('OPEN','REGRESSION','FAILED','VERIFIED','REWORK','CLOSED')),
    version integer not null default 1, created_at timestamptz not null default clock_timestamp(),
    foreign key(rule_id,job_id) references cw_eval_alert_seen(rule_id,job_id),
    unique(rule_id,job_id),
    check((state='OPEN') = (suite_id is null)),
    check(state not in ('VERIFIED','CLOSED','FAILED') or verified_id is not null)
);
create index cw_eval_alert_recent on cw_eval_alert(created_at desc,id);
create index cw_eval_alert_unread on cw_eval_alert(rule_id) where notice and not opened;
create table cw_eval_alert_action (
    alert_id uuid not null references cw_eval_alert(id), seq bigint generated always as identity,
    action text not null, actor text not null, client text not null, job_id uuid references cw_eval_job(id),
    created_at timestamptz not null default clock_timestamp(),
    primary key(alert_id,seq),
    unique(alert_id,job_id)
);
