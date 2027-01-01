create table runtime.cw_source_access (
    project varchar(64) not null, source_id uuid not null, active boolean not null, version bigint not null,
    primary key(project, source_id)
);
insert into runtime.cw_source_access select project,id,active,revision from public.cw_chunk;
create table runtime.cw_flow_access (
    project varchar(64) not null, flow_key varchar(64) not null, enabled boolean not null, revision bigint not null,
    primary key(project,flow_key)
);
insert into runtime.cw_flow_access select project,resource_key,enabled,revision
from public.cw_resource where kind='WORKFLOW';

create table runtime.cw_request_second (like public.cw_quota_second including all);
alter table runtime.cw_request_second add constraint request_counter_only check (metric='requests');
insert into runtime.cw_request_second select * from public.cw_quota_second where metric='requests';
