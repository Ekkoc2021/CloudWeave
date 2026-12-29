-- The judge run is the sole model call. Its ACL, pricing and release pin are enforced by RunStore.
create table cw_eval_probe (
    id uuid primary key, project text not null, client text not null, actor text not null,
    idem text not null, request jsonb not null, run_id uuid unique not null references cw_run(id),
    release_id uuid not null, created_at timestamptz not null default clock_timestamp(),
    unique(project,client,actor,idem)
);
create index cw_eval_probe_owner on cw_eval_probe(project,client,actor,created_at desc);
create index cw_eval_probe_run on cw_eval_probe(project,run_id);
