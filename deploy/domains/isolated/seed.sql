insert into cw_event(run_id,seq,kind,data)
values ('13000000-0000-0000-0000-000000000001',1,'answer.delta','{"text":"fixture"}');
insert into cw_library_charge(project,kb,searched,tokens) values ('lab','line',true,12);
insert into cw_breaker(project,policy_ref,provider,model) values ('lab','line@1','fixture','fixture');
insert into cw_admission(id,project,actor,kind,decision,revision,lock_us)
values (gen_random_uuid(),'lab','operator','line','ALLOW',1,0);
insert into cw_mcp_registration(project,alias,status,config,contract,endpoint,parameter,submitted_by)
values ('lab','line','PENDING','{}','{}','http://127.0.0.1','line','fixture');
insert into cw_job_outbox(id,kind,attempts,next_at,lease,received_at,dead_at) values
('19000000-0000-0000-0000-000000000001','INGEST',2,now()-interval '1 hour',null,null,null),
('19000000-0000-0000-0000-000000000002','INGEST',1,now(),null,now(),null),
('19000000-0000-0000-0000-000000000003','EVAL',3,now()+interval '30 seconds',gen_random_uuid(),null,null),
('19000000-0000-0000-0000-000000000004','EVAL',8,now(),null,null,now());
