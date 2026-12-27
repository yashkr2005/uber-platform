#!/usr/bin/env bash
# =============================================================================
# Starts the read replica: a copy of the whole database that follows the main one
# by streaming replication. Long lists of the past are read from it, so that they
# never slow down a booking (core-platform: ReadReplica).
#
# First start, or the main database is another one than before (`make reset`):
# copies everything. After that it only fetches what is new.
#
# The password comes from the environment and lives in a file only this container
# has. pg_basebackup -R would write it into the data directory.
# =============================================================================
set -euo pipefail

: "${PRIMARY_HOST:?}" "${REPLICATION_PASSWORD:?}" "${PGDATA:?}"
umask 077
export PGPASSFILE=/tmp/.pgpass
printf '%s:5432:*:uber_replica:%s\n' "$PRIMARY_HOST" "$REPLICATION_PASSWORD" > "$PGPASSFILE"
unset REPLICATION_PASSWORD
# verify-full: only our own database gets the password, and nobody can read along.
PRIMARY="host=$PRIMARY_HOST port=5432 user=uber_replica application_name=uber_replica connect_timeout=5 sslmode=verify-full sslrootcert=/tls/ca.crt"

# Every database has a number of its own, given at its creation; a copy has that of its original.
copy_of() { [[ -s "$PGDATA/PG_VERSION" ]] && pg_controldata "$PGDATA" | awk -F: '/system identifier/ {gsub(/ /, "", $2); print $2}' || true; }
main_id() { psql "$PRIMARY replication=1 dbname=postgres" -XAtc 'IDENTIFY_SYSTEM' | cut -d'|' -f1; }

have="$(copy_of)"
want="$(main_id || true)"
if [[ -z "$want" && -z "$have" ]]; then
  echo "the main database does not answer, and there is no copy yet" >&2
  exit 1   # compose tries again
fi
if [[ -n "$want" && "$have" != "$want" ]]; then
  echo "copying the whole database from $PRIMARY_HOST"
  mkdir -p "$PGDATA"
  find "$PGDATA" -mindepth 1 -delete   # an unfinished copy, or one of another database
  pg_basebackup -d "$PRIMARY" -D "$PGDATA" -X stream -c fast
  chmod 700 "$PGDATA"                  # Postgres refuses a folder that others may read
fi
touch "$PGDATA/standby.signal"   # "follow the main database, accept only reads"

exec postgres \
  -c hba_file=/etc/postgresql/pg_hba.conf \
  -c ssl=on -c ssl_cert_file=/tls/tls.crt -c ssl_key_file=/tls/tls.key -c ssl_min_protocol_version=TLSv1.3 \
  -c primary_conninfo="$PRIMARY passfile=$PGPASSFILE" \
  -c hot_standby=on \
  -c max_connections=200 `# at least as many as the main database, or it refuses to start` \
  -c shared_buffers="${SHARED_BUFFERS:-64MB}" \
  -c max_standby_streaming_delay=5s `# a long query is cancelled rather than letting the copy fall behind` \
  -c log_error_verbosity=terse
