#!/usr/bin/env bash
# =============================================================================
# events-resend.sh: Kafka has lost its disk. Its topics are made again, and the database
# sends the events of the rides once more. It keeps them for 7 days.
#
#   make events-resend SINCE="2026-12-28 10:00"     your time; +05:30 may be added
#
# SINCE: a few minutes before the disk was lost. Too early costs time and nothing else:
# who has already seen an event ignores it, so nobody is charged twice (PaymentsIT) and no
# phone shows old news. docs/RUNBOOKS.md, "Kafka has lost its data".
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
env_of() { sed -n "s/^$1=//p" infra/.env; }
db=${EVENTS_DB:-$(env_of POSTGRES_DB)}      # another one only in tests/chaos/drills.py
since=$(python3 scripts/ops/when.py "${SINCE:-}")
in_db() { docker exec -i -e PGOPTIONS="-c events.since=${since// /\\ }" uber-postgres psql -U "$(env_of POSTGRES_USER)" -d "$db" -XAt -v ON_ERROR_STOP=1 "$@"; }

docker start -a uber-kafka-init      # the topics, and who may use them; what is there stays
echo "The topics are there after $SECONDS s."
now=$(in_db -c "SELECT now()")       # people go on riding: only what is older has to be sent before this ends
echo "Sent again: $(in_db < infra/postgres/events-resend.sql | sed 's/^UPDATE //') events."
began=$SECONDS
while waiting=$(in_db -c "SELECT count(*) FROM outbox_events WHERE status = 'PENDING' AND created_at <= '$now'"); (( waiting > 0 )); do
  if (( SECONDS - began > 600 )); then
    echo "$waiting still wait after 10 minutes. Why: SELECT last_error, count(*) FROM outbox_events WHERE status = 'PENDING' GROUP BY 1;" >&2
    exit 1
  fi
  sleep 1
done
echo "All of them are in Kafka after $((SECONDS - began)) s."
