create extension if not exists vector;
create table cw_kb (
    project varchar(64) not null,
    kb varchar(64) not null,
    revision bigint not null default 0,
    model varchar(128) not null,
    primary key(project,kb)
);
create table cw_chunk (
    id uuid primary key,
    project varchar(64) not null,
    kb varchar(64) not null,
    document_key varchar(64) not null,
    title varchar(140) not null,
    locator varchar(128) not null,
    content text not null,
    embedding vector(1024) not null,
    keywords tsvector not null,
    revision bigint not null,
    active boolean not null default true,
    foreign key(project,kb) references cw_kb(project,kb)
);
create index cw_current on cw_chunk(project,kb,document_key) where active;
create index cw_terms on cw_chunk using gin(keywords) where active;
