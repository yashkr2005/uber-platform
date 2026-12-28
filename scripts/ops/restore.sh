#!/usr/bin/env bash
# =============================================================================
# restore.sh: gives the database back as it was at a certain second, after somebody has
# deleted what they should not have, or after the disk with the database is gone.
#
#   make restore AT="2026-12-27 18:30"          your time; +05:30 may be added
#   make restore                                everything up to the newest change
#
# What was written after that second is gone for everybody: accounts, rides, payments. So it
# asks first (SURE=yes: does not ask). Nobody can book while it works, a minute or two.
#
# The database as it is now is kept in the volume pg_backups (before-restore-….tar.zst), and
# so are the copies made until now: with the wrong second, simply do it again with
#   BACKUP_FOLDER=/var/lib/postgresql/data/<…>-until-<…> make restore AT=…
# `make backup-list` shows what there is. The money that was collected after that second is
# still at the payment provider, and tonight's reconciliation lists it (docs/RUNBOOKS.md).
#
# After going back to an earlier second everybody has to log in again: also those whose logins
# were ended after it (a stolen phone, a new password, somebody who was blocked), and the
# database does not know any more who that was.
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
env_of() { sed -n "s/^$1=//p" infra/.env; }
runs() { [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ]]; }
healthy() {
  for _ in $(seq 240); do [[ "$(docker inspect -f '{{.State.Health.Status}}' "$1" 2>/dev/null)" == healthy ]] && return 0; sleep 0.5; done
  echo "$1 is not healthy: docker logs $1" >&2; return 1
}
IMAGE=$(docker inspect -f '{{.Config.Image}}' uber-postgres)

time=""
if [[ -n "${AT:-}" ]]; then time=$(python3 scripts/ops/when.py "$AT"); fi
if [[ "$(docker inspect -f '{{.Config.Image}}' uber-core-platform 2>/dev/null)" == maven:* ]]; then
  echo "core-platform runs from its source (make core-run): stop it there first." >&2; exit 1
fi
if [[ "${SURE:-}" != yes ]]; then
  echo "The database goes back to ${time:-its newest change}. Everything written after that is gone for everybody."
  read -rp "Type yes to do it: " sure
  [[ "$sure" == yes ]] || { echo "Nothing was changed."; exit 1; }
fi

began=$SECONDS
writers=()
for c in uber-core-platform uber-pgbouncer; do if runs "$c"; then writers+=("$c"); docker stop "$c" >/dev/null; fi; done
if runs uber-postgres && runs uber-postgres-backup; then      # the last changes too
  lsn=$(docker exec uber-postgres psql -U "$(env_of POSTGRES_USER)" -d postgres -XAtc 'SELECT pg_switch_wal()')
  for _ in $(seq 60); do
    [[ "$(docker exec uber-postgres psql -U "$(env_of POSTGRES_USER)" -d postgres -XAtc "SELECT restart_lsn >= '$lsn' FROM pg_replication_slots WHERE slot_name = 'backup'")" == t ]] && break
    sleep 0.5
  done
fi
docker stop uber-postgres-backup uber-postgres-replica uber-postgres >/dev/null
start_all() {        # with something to change in the database before anybody can reach it
  docker start uber-postgres >/dev/null
  healthy uber-postgres
  docker start -a uber-db-roles                  # the passwords of today, whatever they were then
  if docker inspect uber-core-migrate >/dev/null 2>&1; then docker start -a uber-core-migrate >/dev/null; fi   # and the tables of today
  if [[ -n "${1:-}" ]]; then docker exec uber-postgres psql -U "$(env_of POSTGRES_USER)" -d "$(env_of POSTGRES_DB)" -XAtq -v ON_ERROR_STOP=1 -c "$1"; fi
  docker start uber-postgres-backup uber-pgbouncer >/dev/null
  if ((${#writers[@]})); then docker start "${writers[@]}" >/dev/null; for c in "${writers[@]}"; do healthy "$c"; done; fi
}

if ! docker run --rm --network none --user postgres --cap-drop ALL --security-opt no-new-privileges --read-only --tmpfs /tmp \
    -v uber-platform_pg_backups:/var/lib/postgresql/data -v uber-platform_pg_data:/target -v "$PWD/infra/postgres/backup.sh:/backup.sh:ro" \
    -e PGADMIN="$(env_of POSTGRES_USER)" -e PGDB="$(env_of POSTGRES_DB)" -e BACKUP_FOLDER --entrypoint bash "$IMAGE" /backup.sh restore /target "$time"; then
  echo "The restore did not work. Starting everything again as it was." >&2
  start_all
  docker start uber-postgres-replica >/dev/null
  exit 1
fi
# Each login belongs to a generation (users.session_generation), and Redis still knows the logins
# from after that second. By 1,000, because one step could be the number a thief's login has.
again=""
if [[ -n "$time" ]]; then again="UPDATE users SET session_generation = session_generation + 1000, version = version + 1"; fi
start_all "$again"
make -s replica-rebuild          # the copy for reading has seen the future; it begins anew
echo "The database is back after $((SECONDS - began)) s. A new backup is being made: docker logs -f uber-postgres-backup"
