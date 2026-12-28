-- Mixed deployments must never let legacy consumers execute the evaluation as a business job.
-- NOT VALID preserves old published references and avoids scanning historical rows on deploy.
alter table cw_run add column assessment_claimed boolean not null default false;
alter table cw_run add constraint cw_assessment_worker
    check(not assessment or status <> 'running' or assessment_claimed) not valid;
alter table cw_skill_review add constraint cw_publish_with_exam
    check(state <> 'PUBLISHED' or exam is not null) not valid;
