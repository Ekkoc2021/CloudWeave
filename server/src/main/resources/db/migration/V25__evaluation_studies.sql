-- Restrict history to the grant epoch; never duplicate prompts, responses or OTLP payloads.
create table cw_eval_study (
    id uuid primary key,
    project text not null,
    client text not null,
    actor text not null,
    kind text not null,
    phase integer not null,
    jobs uuid[] not null,
    passed boolean not null,
    metrics jsonb not null,
    created_at timestamptz not null default clock_timestamp(),
    check(cardinality(jobs) <= 24)
);
create index cw_eval_study_recent on cw_eval_study(project,client,actor,created_at desc,id);
