-- Offboarding is permanent. Ordinary suspension remains reversible and keeps API keys independent.
alter table cw_account
    add column offboarded boolean not null default false,
    add column scim_id uuid unique,
    add column scim_issuer varchar(512),
    add column scim_external varchar(255),
    add unique(scim_issuer,scim_external),
    add constraint cw_departed_disabled check (not offboarded or not enabled),
    add constraint cw_directory_identity check (
        num_nonnulls(scim_id, scim_issuer, scim_external)=0
        or (num_nonnulls(scim_id, scim_issuer, scim_external)=3
            and oidc_subject is not null and not super_admin));

alter table cw_member
    add column retired boolean not null default false,
    add constraint cw_retired_no_key check (
        not retired or (secret_hash is null and profile->>'enabled'='false'));

-- Ownership is proven through the console and member credentials. Service keys have no row.
create table cw_personal_key (
    project varchar(64) not null,
    member varchar(64) not null,
    username varchar(48) not null references cw_account(username),
    verified_at timestamptz not null default clock_timestamp(),
    primary key (project,member),
    foreign key (project,member) references cw_member(project,member),
    check (member=username)
);
create index cw_member_person_lookup on cw_member(member,project);
create index cw_delegation_person_lookup on cw_delegation(project,member) where revoked_at is null;

-- Preserve audit evidence without storing credentials, external identifiers or conversation data.
create table cw_offboarding (
    username varchar(48) primary key references cw_account(username),
    performed_by varchar(48) not null,
    reason varchar(180) not null,
    completed_at timestamptz not null default clock_timestamp(),
    evidence jsonb not null
);
