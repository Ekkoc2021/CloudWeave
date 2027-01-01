-- Sealed V42 snapshot only. There is no cross-schema dependency in the running system.
create table model.cw_project_rate(project varchar(64) primary key,revision bigint not null,config jsonb not null);
insert into model.cw_project_rate select r.project,r.revision,v.config
from public.cw_resource r join public.cw_resource_version v using(project,kind,resource_key,revision)
where r.kind='QUOTA' and r.resource_key='project';
delete from public.cw_quota_second where metric='requests';

create table knowledge.cw_ingest_delivery (like public.cw_job_outbox including all);
alter table knowledge.cw_ingest_delivery add check (kind='INGEST');
create table evaluation.cw_assessment_delivery (like public.cw_job_outbox including all);
alter table evaluation.cw_assessment_delivery add check (kind='EVAL');

-- The original V42 queue is retained as history on Online. Copy only at sealed
-- bootstrap, before workers have credentials. Preserve IDs, acknowledgements,
-- leases and retry windows so the first worker honours the old in-flight interval.
insert into knowledge.cw_ingest_delivery select * from public.cw_job_outbox where kind='INGEST';
insert into evaluation.cw_assessment_delivery select * from public.cw_job_outbox where kind='EVAL';

create table iam.cw_work_cursor (
    origin varchar(16) not null, project varchar(64) not null, ref varchar(80) not null,
    last_seen bigint not null, primary key(origin,project,ref)
);
create table iam.cw_audit_receipt (
    id uuid primary key, origin varchar(16) not null, received_at timestamptz not null default now()
);
