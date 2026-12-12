#!/usr/bin/env bash
# =============================================================================
# verify-migrations.sh
#
# Applies every Flyway migration (V*.sql, in version order) plus the schema
# guardrail tests inside ONE transaction, in a throwaway schema, then ROLLS
# BACK. Safe to run against any database at any time, including one Flyway
# has already migrated: nothing is committed and public.* is never touched.
#
# Usage (from anywhere):
#   scripts/db/verify-migrations.sh
#
# By default it runs psql inside the uber-postgres container (direct to
# Postgres on 5432, not through PgBouncer). Override with PSQL_CMD, e.g.:
#   PSQL_CMD="psql -h localhost -p 5432 -U uber_admin -d uber_core" scripts/db/verify-migrations.sh
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MIGRATIONS_DIR="$ROOT/services/core-platform/src/main/resources/db/migration"
# Test files run in name order: 00_test_helpers.sql, 01_v1_..., 02_v2_..., ...
TESTS_DIR="$ROOT/services/core-platform/src/test/resources/db/verify"

if [[ -n "${PSQL_CMD:-}" ]]; then
  # shellcheck disable=SC2206  # intentional word splitting of a command line
  PSQL=($PSQL_CMD)
else
  # Inside the container psql uses the Unix socket, which pg_hba.conf trusts,
  # so no password is needed. User and database come from infra/.env.
  export PATH="$PATH:$HOME/.docker/bin"
  [[ -f "$ROOT/infra/.env" ]] && { set -a; . "$ROOT/infra/.env"; set +a; }
  PSQL=(docker exec -i uber-postgres
        psql -U "${POSTGRES_USER:-uber_admin}" -d "${POSTGRES_DB:-uber_core}")
fi

# Version-ordered list (V1, V2, ..., V10 -- numeric, not lexical) without GNU `sort -V`.
MIGRATIONS=()
while IFS= read -r f; do MIGRATIONS+=("$f"); done < <(
  find "$MIGRATIONS_DIR" -maxdepth 1 -name 'V*__*.sql' \
    | awk -F/ '{ name=$NF; v=substr(name, 2, index(name, "__") - 2); print v "\t" $0 }' \
    | sort -t "$(printf '\t')" -k1,1n \
    | cut -f2
)

if [[ ${#MIGRATIONS[@]} -eq 0 ]]; then
  echo "No migrations found in $MIGRATIONS_DIR" >&2
  exit 1
fi

{
  echo 'BEGIN;'
  # Isolated scratch schema: migrations create their objects here, not in public.
  echo 'CREATE SCHEMA verify_migrations_tmp;'
  echo 'SET LOCAL search_path = verify_migrations_tmp;'
  for f in "${MIGRATIONS[@]}"; do
    echo "\\echo '>> applying $(basename "$f")'"
    cat "$f"
    echo
  done
  for f in "$TESTS_DIR"/[0-9][0-9]_*.sql; do
    cat "$f"
    echo
  done
  echo "\\echo ''"
  echo "\\echo '== ALL SCHEMA GUARDRAIL TESTS PASSED (rolling back) =========================='"
  echo 'ROLLBACK;'
} | "${PSQL[@]}" -X -q -v ON_ERROR_STOP=1 -o /dev/null  # -o hides result grids; PASS/FAIL notices still print
