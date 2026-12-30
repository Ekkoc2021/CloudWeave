-- REVIEWER is a scoped project role, never a project administrator or service key role.
alter table cw_space_role drop constraint cw_space_role_base_role_check;
alter table cw_space_role add constraint cw_space_role_base_role_check
    check (base_role in ('ADMIN','DEVELOPER','VIEWER','REVIEWER'));

-- A verified alias preserves the original approving subject across login channels.
-- Its credential, grant epoch, and administrative privileges are never copied.
alter table cw_space_grant add column review_member varchar(64),
    add constraint cw_review_member_self check (review_member is null or review_member=username),
    add foreign key(project,review_member) references cw_member(project,member);
