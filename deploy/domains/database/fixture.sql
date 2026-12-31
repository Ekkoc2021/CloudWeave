-- Only for a freshly created local rehearsal database, before moving V42 tables.
insert into cw_resource(project,kind,resource_key,revision,enabled)
select 'lab', kind, 'line', 1, true from unnest(array[
    'MODEL','POLICY','SKILL','WORKFLOW','LAUNCH','TEMPLATE','MEMORY','GUARD','QUOTA','RETRIEVAL'
]) kind;
insert into cw_resource_version(project,kind,resource_key,revision,config,created_by)
select project,kind,resource_key,revision,'{}','fixture' from cw_resource;
insert into cw_agent(project,agent_key,draft,revision) values('lab','line','{}',1);
insert into cw_release(id,project,agent_key,revision,spec,created_by)
values('11000000-0000-0000-0000-000000000001','lab','line',1,'{}','fixture');
update cw_agent set active_id='11000000-0000-0000-0000-000000000001' where project='lab';
insert into cw_conversation(id,project,client,actor,agent_key)
values('12000000-0000-0000-0000-000000000001','lab','fixture','operator','line');
insert into cw_run(id,project,client,actor,agent_key,conversation_id,release_id,idem_key,request,status,due_at)
values('13000000-0000-0000-0000-000000000001','lab','fixture','operator','line',
       '12000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001',
       'demo','{}','completed',now());
insert into cw_kb(project,kb,revision,model) values ('lab','line',1,'fixture');
insert into cw_chunk(id,project,kb,document_key,title,locator,content,embedding,keywords,revision)
values(gen_random_uuid(),'lab','line','order','line','1','maintenance',
       array_prepend(1::real,array_fill(0::real,array[1023]))::vector,to_tsvector('simple','line'),1);
insert into cw_audit(project,client,actor,action,target) values ('lab','fixture','operator','publish','line');
insert into cw_eval_suite(id,project,client,actor,suite_key,revision,title,questions,policy)
values('14000000-0000-0000-0000-000000000001','lab','fixture','operator','line',1,'line','[]','{}');
insert into cw_eval_job(id,project,client,actor,idem,request,suite_id,title,mode,priority,total,status,done,agent_key,release_id,finished_at)
values('15000000-0000-0000-0000-000000000001','lab','fixture','operator','demo','{}',
       '14000000-0000-0000-0000-000000000001','line','LIVE',3,1,'COMPLETED',1,'line','11000000-0000-0000-0000-000000000001',now());
insert into cw_eval_sample(job_id,position,question_id,payload,target_run)
values('15000000-0000-0000-0000-000000000001',0,'demo','{}','13000000-0000-0000-0000-000000000001');
