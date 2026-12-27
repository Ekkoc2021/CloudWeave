#!/bin/sh
# Execute inside a dedicated PostgreSQL test container. Never restore into a pre-existing database.
set -eu
umask 077
: "${PGUSER:?set test database owner}"
: "${SOURCE_DB:?set disposable database}"
: "${RESTORE_DB:?new database with prefix cw14_restore_}"
case "$RESTORE_DB" in cw14_restore_?*) ;; *) exit 2 ;; esac
case "$RESTORE_DB$SOURCE_DB" in *[!a-zA-Z0-9_]*) exit 2 ;; esac
[ "${#RESTORE_DB}" -le 60 ] && [ "$RESTORE_DB" != "$SOURCE_DB" ] || exit 2
dump=$(mktemp /tmp/cw14.XXXXXXXX)
trap 'rm -f -- "$dump"' EXIT
pg_dump --format=custom --no-owner --no-acl --file="$dump" "$SOURCE_DB"
createdb "$RESTORE_DB"
pg_restore --exit-on-error --single-transaction --no-owner --no-privileges -d "$RESTORE_DB" "$dump"
psql -X -v ON_ERROR_STOP=1 -d "$RESTORE_DB" -c "select max(installed_rank) as migrations from flyway_schema_history where success; select status,count(*) from cw_flow group by status; select count(*) as subruns from cw_run where flow_id is not null"
