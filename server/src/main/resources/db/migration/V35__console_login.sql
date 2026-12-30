-- Console users do not replace service credentials, cw_member keys or delegations.
create table cw_account (
    username varchar(48) primary key,
    display_name varchar(128) not null,
    password_hash text,
    super_admin boolean not null default false,
    enabled boolean not null default true,
    department varchar(64),
    version bigint not null default 1 check (version>0),
    must_change boolean not null default false,
    oidc_subject varchar(512) unique,
    ldap_subject varchar(512) unique,
    mfa_secret text,
    mfa_step bigint,
    check (num_nonnulls(password_hash,oidc_subject,ldap_subject)=1),
    check (not super_admin or password_hash is not null)
);
-- Single row serializes setup even across replicas. Never erase it on disable/reset.
create table cw_install (
    singleton boolean primary key check(singleton),
    created_by varchar(48) not null references cw_account(username),
    created_at timestamptz not null default clock_timestamp()
);
create table cw_login_session (
    id uuid primary key,
    username varchar(48) references cw_account(username) not null,
    token_hash char(64) unique not null,
    created_at timestamptz not null default clock_timestamp(),
    expires_at timestamptz not null,
    pending_mfa text,
    pending_until timestamptz
);
create index cw_login_principal on cw_login_session(username);
create index cw_login_expiry on cw_login_session(expires_at);
create table cw_console_ticket (
    id uuid primary key,
    session_id uuid references cw_login_session(id) on delete cascade not null,
    project varchar(64) not null,
    token_hash char(64) unique not null,
    unique(session_id,project)
);
create index cw_ticket_project on cw_console_ticket(project);
create table cw_login_limit (
    bucket char(64) primary key, window_end timestamptz not null, attempts int not null
);
create index cw_limit_end on cw_login_limit(window_end);
create table cw_identity_log (
    id bigserial primary key,
    at timestamptz not null default clock_timestamp(),
    username varchar(48) not null, action varchar(64) not null, target varchar(180) not null,
    success boolean not null
);
create index cw_login_by_user on cw_identity_log(username,id desc);
create table cw_oidc_flow (
    state_hash varchar(64) primary key, binding_hash varchar(64) not null, verifier varchar(64) not null,
    nonce varchar(64) not null, expires_at timestamptz not null
);
