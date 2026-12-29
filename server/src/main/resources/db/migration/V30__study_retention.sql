-- Cold monthly counts exclude all case IDs, metrics, prompts, raw traces and timestamps.
-- Authorization is bound to the original grant and project as it is for active study history.
create table cw_eval_month (
    project text not null, client text not null, actor text not null,
    month date not null, phase integer not null, kind text not null,
    total bigint not null check (total > 0), passed bigint not null check(passed between 0 and total),
    primary key(month,project,client,actor,phase,kind)
);
create index cw_eval_study_expiry on cw_eval_study(created_at,id);
create index cw_eval_month_owner on cw_eval_month(project,client,actor,month desc);
