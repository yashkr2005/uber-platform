#!/usr/bin/env bash
# =============================================================================
# Backups of the database (compose service postgres-backup).
#
#   every change   is streamed here as it happens (pg_receivewal), so that a crash of the
#                  main database's disk costs the last moment and not the last day
#   once a day     the whole database is copied, and the copy is PROVEN: unpacked into an
#                  empty database, brought up to the newest change, and the books added up.
#                  A backup nobody has ever restored is only a hope.
#
# Together they give the database back as it was at any second since the oldest copy:
# `make restore AT="2026-12-27 18:30"` (scripts/ops/restore.sh, docs/RUNBOOKS.md).
#
# Everything lies in the volume pg_backups. That protects against a broken database and
# against people, not against a broken disk or a lost server: there, the folder has to be
# copied to another place as well. Phone numbers and mail addresses in it are encrypted
# with AUTH_PII_KEY, which is NOT in the backup: keep it somewhere else, or they are gone
# (docs/KEYS.md). Names and trips are readable: treat a copy like the database itself.
#
#   ROOT/7588…/base/20261227T031502Z/   the copies, named after the moment they were complete
#   ROOT/7588…/wal/                     all changes since the oldest of them
#   ROOT/7588…-until-20261227T…/        the same of the time before a restore
#   ROOT/before-restore-20261227T….tar.zst   the database that a restore replaced; both go after 30 days
#
# Usage: backup.sh run | take | prove [RESTORE_POINT] | list | restore FOLDER [TIME]
# =============================================================================
set -euo pipefail

ROOT=${BACKUP_ROOT:-/var/lib/postgresql/data}   # the volume; there, because the image gives this folder to the right user
KEEP=${BACKUP_KEEP:-7}                           # copies, each with all changes since
EVERY=${BACKUP_EVERY:-86400}
KEEP_REPLACED_DAYS=${BACKUP_KEEP_REPLACED_DAYS:-30}   # what a restore has replaced; time enough to notice that it was the wrong second
SLOT=backup
umask 077
# "|| return 1" stands behind so many commands because `set -e` does nothing in a function whose
# result somebody asks for (if, &&, ||): a copy that broke off would be taken for a whole one.

say() { printf '{"@timestamp":"%s","service.name":"postgres-backup","message":"%s"%s}\n' "$(date -u +%FT%TZ)" "$1" "${2:+,$2}"; }
now() { date -u +%Y%m%dT%H%M%SZ; }

# --- One file of changes ---------------------------------------------------------
# During a restore Postgres asks for one after the other until there is no more
# (restore_command = 'backup.sh wal FILE TARGET').
if [[ "${1:-}" == wal ]]; then
  for from in "$BACKUP_FOLDER/wal/$2" "$BACKUP_FOLDER/wal/$2.partial"; do
    [[ -f "$from.zst" ]] && exec zstd -dqf "$from.zst" -o "$3"
    [[ -f "$from" ]] && exec cp "$from" "$3"
  done
  exit 1
fi

: "${PGADMIN:?}" "${PGDB:?}"

# --- The main database -------------------------------------------------------------
login() {
  : "${PRIMARY_HOST:?}" "${BACKUP_DB_PASSWORD:?}"
  export PGPASSFILE=/tmp/.pgpass
  printf '%s:5432:*:uber_backup:%s\n' "$PRIMARY_HOST" "$BACKUP_DB_PASSWORD" > "$PGPASSFILE"
  # verify-full: only our own database gets the password, and nobody can read along.
  MAIN="host=$PRIMARY_HOST port=5432 user=uber_backup application_name=uber_backup connect_timeout=5 sslmode=verify-full sslrootcert=/tls/ca.crt"
}
ask() { psql "$MAIN dbname=$PGDB" -XAtq -v ON_ERROR_STOP=1 "$@"; }

# Every database has a number of its own, given at its creation. Backups of another one (after
# `make reset`) stay apart: mixed up, they would be worthless.
folder() {
  local id
  id=$(psql "$MAIN replication=1 dbname=postgres" -XAtc 'IDENTIFY_SYSTEM' | cut -d'|' -f1)
  [[ "$id" =~ ^[0-9]+$ ]] || return 1
  echo "$ROOT/$id"
}
copies() { find "$1/base" -mindepth 1 -maxdepth 1 -type d ! -name '*.partial' 2>/dev/null | sort; }

# --- The copy --------------------------------------------------------------------
take() {
  local name size new=$BACKUP_FOLDER/base/new.partial
  mkdir -p "$BACKUP_FOLDER/base" && rm -rf "$new" || return 1
  # With the changes made while it is copied (-X stream), so that each copy is complete in itself.
  pg_basebackup -d "$MAIN" -D "$new" -Ft -X stream -Z client-zstd:3 --manifest-checksums=SHA256 -c fast || return 1
  name=$(now)
  mv "$new" "$BACKUP_FOLDER/base/$name" || return 1      # whatever has a name like this is whole
  size=$(du -sk "$BACKUP_FOLDER/base/$name" | cut -f1)
  ask -v name="$name" -v size="$size" <<<"INSERT INTO backups (name, size_bytes) VALUES (:'name', :'size'::bigint * 1024)" || return 1
  # Copies before this one that could not be restored are of no use, and must not fill the disk.
  copies "$BACKUP_FOLDER" | sed '$d' | while read -r old; do [[ -e "$old/proven" ]] || rm -rf "$old"; done
  say backup_taken "\"name\":\"$name\",\"kilobytes\":$size"
}

# --- Bringing a copy back ------------------------------------------------------------
# recover FOLDER [name|time VALUE]: unpacks the newest copy that is old enough, lets Postgres take in
# all changes since then (until VALUE), and asks it the questions that matter. The database runs
# afterwards, for on_it, and nobody else can reach it: it has no network.
on_it() { psql -h /tmp -p 5433 -U "$PGADMIN" -d "$PGDB" -XAtq -v ON_ERROR_STOP=1 "$@"; }
recover() {
  local to=$1 what=${2:-} value=${3:-} before=9 wrong log=$ROOT/.recover.log
  if [[ "$what" == time ]]; then           # 2026-12-27 13:00:00.000000+00 -> 20261227T130000Z
    before=${value%%.*}; before=${before//[-:]/}; before="${before/ /T}Z"
  fi
  COPY=$(copies "$BACKUP_FOLDER" | awk -F/ -v before="$before" '$NF < before' | tail -1)
  [[ -n "$COPY" ]] || { echo "There is no copy that is old enough. There are:" >&2; copies "$BACKUP_FOLDER" >&2; return 1; }
  rm -rf "$to" && mkdir -p "$to/pg_wal" || return 1
  zstd -dqc "$COPY/base.tar.zst" | tar -xf - -C "$to" || return 1
  if [[ -f "$COPY/pg_wal.tar.zst" ]]; then
    zstd -dqc "$COPY/pg_wal.tar.zst" | tar -xf - -C "$to/pg_wal" || return 1
  else
    tar -xf "$COPY/pg_wal.tar" -C "$to/pg_wal" || return 1
  fi
  # Every file must have the checksum it had in the main database.
  cp "$COPY/backup_manifest" "$to/" && pg_verifybackup -q "$to" >&2 && rm "$to/backup_manifest" || return 1
  chmod 700 "$to" && cp "$to/postgresql.auto.conf" "$to/.auto.conf" || return 1
  {
    echo "restore_command = 'BACKUP_FOLDER=$BACKUP_FOLDER bash $0 wal %f \"%p\"'"
    echo "recovery_target_action = promote"
    if [[ -n "$what" ]]; then echo "recovery_target_$what = '${value//\'/}'"; fi
  } >> "$to/postgresql.auto.conf" || return 1
  touch "$to/recovery.signal" && echo 'local all all trust' > "$to/.hba.conf" || return 1
  : > "$log"
  if ! pg_ctl -D "$to" -s -w -t 3600 -l "$log" -o "-c listen_addresses='' -c unix_socket_directories=/tmp -c port=5433 -c ssl=off -c hba_file=$to/.hba.conf \
      -c shared_buffers=32MB -c max_connections=20 -c hot_standby=off -c max_wal_size=256MB -c autovacuum=off" start; then
    tail -20 "$log" >&2
    return 1
  fi
  # "Started" also means "is taking in the changes". It answers when it has them all.
  until on_it -c 'SELECT 1' > /dev/null 2>&1; do
    pg_ctl -D "$to" status > /dev/null || { tail -20 "$log" >&2; return 1; }
    sleep 0.2
  done
  # Every movement of money has two sides, every payment a ride, and every index fits its table.
  wrong=$(on_it <<'SQL'
SELECT 'a movement of money is not balanced: ' || transaction_id FROM ledger_entries GROUP BY transaction_id
HAVING sum(CASE direction WHEN 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END) <> 0
UNION ALL SELECT 'a paid trip is missing: ' || p.trip_id FROM payments p WHERE NOT EXISTS (SELECT 1 FROM trips t WHERE t.trip_id = p.trip_id)
UNION ALL SELECT 'an index does not fit its table: ' || indexrelid::regclass FROM pg_index WHERE NOT indisvalid
LIMIT 10
SQL
) || return 1
  if [[ -n "$wrong" ]]; then echo "$wrong" >&2; return 1; fi
  LAST=$(sed -n 's/.*last completed transaction was at log time //p' "$log" | tail -1)
}
stop_it() { if [[ -f "$1/postmaster.pid" ]]; then pg_ctl -D "$1" -m "$2" -s -w -t 600 stop; fi; }

# --- The proof -------------------------------------------------------------------
# shellcheck disable=SC2120  # its argument comes from the command line (alone, below)
prove() {
  local work=$ROOT/.proof begun=$SECONDS right=yes
  stop_it "$work" immediate
  recover "$work" ${1:+name "$1"} || right=""
  if [[ -n "$right" && -n "${PROOF_QUERY:-}" ]]; then on_it <<<"$PROOF_QUERY" || right=""; fi   # make backup-test compares every row
  stop_it "$work" immediate
  rm -rf "$work"
  if [[ -z "$right" ]]; then say backup_is_worthless "\"name\":\"${COPY##*/}\"" >&2; return 1; fi
  touch "$COPY/proven"
  ask -v name="${COPY##*/}" <<<"UPDATE backups SET restored_at = now() WHERE name = :'name'"
  say backup_proven "\"name\":\"${COPY##*/}\",\"last_change\":\"$LAST\",\"seconds\":$((SECONDS - begun))" >&2
}

# --- The restore ------------------------------------------------------------------
# Puts the database of TIME into FOLDER, whose Postgres is stopped. The new one is complete and its
# books are checked before the old one is touched, and the old one is kept.
restore() {
  local target=$1 time=${2:-} new=$ROOT/.restore when
  when=$(now)
  recover "$new" ${time:+time "$time"} || { stop_it "$new" immediate; rm -rf "$new"; echo "Nothing was changed." >&2; return 1; }
  stop_it "$new" fast
  mv "$new/.auto.conf" "$new/postgresql.auto.conf"
  rm -f "$new/.hba.conf"
  if [[ -n "$(ls -A "$target")" ]]; then
    tar -cf - -C "$target" . | zstd -q -3 -o "$ROOT/before-restore-$when.tar.zst.partial"
    mv "$ROOT/before-restore-$when.tar.zst.partial" "$ROOT/before-restore-$when.tar.zst"
  fi
  find "$target" -mindepth 1 -delete
  cp -a "$new/." "$target/"
  chmod 700 "$target"
  sync
  rm -rf "$new"
  # What happened after TIME belongs to a past that is no longer true. The copies from now on begin
  # anew; the old ones stay, in case TIME was the wrong one.
  mv "$BACKUP_FOLDER" "$BACKUP_FOLDER-until-$when"
  echo "restored from the copy ${COPY##*/}, last change in it: $LAST"
}

# --- What is too old ------------------------------------------------------------------
tidy_up() {
  local old line high low
  copies "$BACKUP_FOLDER" | head -n "-$KEEP" | while read -r old; do rm -rf "$old"; done
  # "Timeline": 1, "Start-LSN": "0/2000028" -> the name of the first file that is needed
  read -r line high low < <(sed -nE 's/.*"Timeline": ([0-9]+), "Start-LSN": "([0-9A-F]+)\/([0-9A-F]+)".*/\1 \2 \3/p' "$(copies "$BACKUP_FOLDER" | head -1)/backup_manifest")
  pg_archivecleanup -x .zst "$BACKUP_FOLDER/wal" "$(printf '%08X%08X%08X' "$line" "$((16#$high))" "$((16#$low / 16777216))")"
}

# What a restore has replaced, and changes from before a hole. How old it is, is in its name:
# the date of the folder is that of the last file somebody put into it.
forget_replaced() {
  local old last
  last=$(date -u -d "@$(($(date +%s) - KEEP_REPLACED_DAYS * 86400))" +%Y%m%dT%H%M%SZ)
  for old in "$ROOT"/before-restore-* "$ROOT"/*-until-* "$ROOT"/*/wal-until-*; do
    if [[ "$old" =~ -([0-9]{8}T[0-9]{6}Z)(\.tar\.zst(\.partial)?)?$ && "${BASH_REMATCH[1]}" < "$last" ]]; then
      rm -rf "$old" && say replaced_database_deleted "\"name\":\"${old##*/}\""
    fi
  done
}

# Finished files get smaller. pg_receivewal itself would also compress the one it is writing, and
# half of a compressed file cannot be read: the last minutes would be lost.
squeeze() {
  local file
  for file in "$BACKUP_FOLDER"/wal/*; do
    if [[ "${file##*/}" =~ ^[0-9A-F]{24}$ ]]; then zstd -q --rm -f "$file"; fi
  done
}

# --- The service ------------------------------------------------------------------------
stream() {
  while true; do
    pg_receivewal -d "$MAIN" -D "$BACKUP_FOLDER/wal" --slot="$SLOT" --create-slot --if-not-exists || true
    # --synchronous: on the disk at once, and not when 16 MB have come together.
    pg_receivewal -d "$MAIN" -D "$BACKUP_FOLDER/wal" --slot="$SLOT" --synchronous --no-loop || true
    # Away for so long that the main database had to throw changes away, before its own disk was full
    # (max_slot_wal_keep_size): there is a hole. Begin anew, with a new copy.
    if [[ "$(ask -c "SELECT wal_status FROM pg_replication_slots WHERE slot_name = '$SLOT'" 2>/dev/null)" == lost ]]; then
      say changes_missing_begin_anew
      # If the database is away again in this moment, the next round does it.
      if touch "$BACKUP_FOLDER/now" && pg_receivewal -d "$MAIN" --drop-slot --slot="$SLOT"; then
        mv "$BACKUP_FOLDER/wal" "$BACKUP_FOLDER/wal-until-$(now)"
        mkdir "$BACKUP_FOLDER/wal"
      fi
    fi
    sleep 5
  done
}

# One at a time: the daily copy, and the one somebody asked for.
alone() {
  exec 9> "$ROOT/.lock"
  flock 9
  "$@"
  flock -u 9
}
take_and_prove() { forget_replaced; take && prove; }

serve() {
  local copy age job streamer
  mkdir -p "$BACKUP_FOLDER/wal" "$BACKUP_FOLDER/base"
  stream &
  streamer=$!
  trap 'kill $(jobs -p) 2>/dev/null; exit 0' TERM INT
  while true; do
    copy=$(copies "$BACKUP_FOLDER" | tail -1)
    age=$EVERY
    if [[ -n "$copy" ]]; then age=$(($(date +%s) - $(stat -c %Y "$copy"))); fi
    job=""
    if ((age >= EVERY)) || [[ -e "$BACKUP_FOLDER/now" ]]; then job=take_and_prove
    elif [[ ! -e "$copy/proven" ]]; then job=prove      # it was stopped in the middle of that
    fi
    if [[ -n "$job" ]]; then
      if [[ -z "$(ask -c "SELECT to_regclass('backups')" 2>/dev/null)" ]]; then
        say no_tables_yet              # a new database: core-platform creates them
      elif alone "$job"; then
        rm -f "$BACKUP_FOLDER/now"
        tidy_up
      else
        say backup_failed_will_retry
        touch "$BACKUP_FOLDER/now"        # with a new copy
        sleep 300 & wait $!
      fi
    fi
    squeeze
    # Without it nothing is saved any more. On a server Docker starts the container again.
    kill -0 "$streamer" 2>/dev/null || { say stream_of_changes_ended; exit 1; }
    sleep 30 & wait $!                # as a job, so that a stop does not wait for it
  done
}

case "${1:-run}" in
  restore)      # the main database is stopped, perhaps for ever: take the folder with the newest copy
    BACKUP_FOLDER=${BACKUP_FOLDER:-$(find "$ROOT" -mindepth 3 -maxdepth 3 -path '*/base/*' ! -name '*.partial' | awk -F/ '$(NF-2) ~ /^[0-9]+$/ {print $NF, $0}' | sort | sed -n '$ s|^[^ ]* \(.*\)/base/.*|\1|p')}
    [[ -n "$BACKUP_FOLDER" ]] || { echo "There is no backup." >&2; exit 1; }
    restore "$2" "${3:-}" ;;
  run | take | prove | list)
    login
    until BACKUP_FOLDER=${BACKUP_FOLDER:-$(folder)} && [[ -n "$BACKUP_FOLDER" ]]; do echo "the main database does not answer" >&2; [[ "${1:-run}" == run ]] || exit 1; sleep 5; done
    case "${1:-run}" in
      run) serve ;;
      take) alone take ;;
      prove) alone prove "${2:-}" ;;
      list) copies "$BACKUP_FOLDER" | sed 's|.*/||' ;;
    esac ;;
  *) echo "Usage: backup.sh run | take | prove [RESTORE_POINT] | list | restore FOLDER [TIME]" >&2; exit 2 ;;
esac
