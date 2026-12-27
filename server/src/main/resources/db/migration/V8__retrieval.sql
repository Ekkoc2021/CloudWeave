-- Skip unavailable evidence in history and in SSE replay after replacement/deletion.
create function cw_live_sources(p_project text, refs jsonb) returns boolean
language sql stable as $$
 select not exists(
   select 1 from jsonb_array_elements(refs) e
   where not exists (select 1 from cw_chunk c
                     where c.project=p_project and c.active and c.id=(e->>'sourceId')::uuid)
 );
$$;

create table cw_ingest (
 id uuid primary key,
 project varchar(64) not null,
 client varchar(64) not null,
 actor varchar(64) not null,
 auth_until timestamptz,
 kb varchar(64) not null,
 document_key varchar(64) not null,
 expected bigint not null,
 title varchar(140) not null,
 embedding_ref varchar(86),
 chunk_size integer not null check (chunk_size between 200 and 1600),
 overlap_size integer not null check (overlap_size between 0 and chunk_size/4),
 pdf boolean not null,
 payload bytea,
 state varchar(16) not null check(state in ('QUEUED','PROCESSING','DONE','FAILED')),
 submitted timestamptz not null default clock_timestamp(),
 deadline timestamptz not null default clock_timestamp()+interval '10 minutes',
 finished timestamptz,
 chunks integer,
 failure varchar(64),
 check((state in ('QUEUED','PROCESSING'))=(payload is not null))
);
create index cw_ingest_list on cw_ingest(project,submitted desc);
create index cw_ingest_queue on cw_ingest(submitted) where state='QUEUED';
create unique index cw_ingest_single on cw_ingest(project,kb,document_key) where state in ('QUEUED','PROCESSING');
