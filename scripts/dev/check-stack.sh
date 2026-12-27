#!/usr/bin/env bash
# =============================================================================
# check-stack.sh: proves every service of the local stack is up AND doing its
# job (logins, auth rules, topics, ports), not just that containers exist.
#
# Usage: make check      (or scripts/dev/check-stack.sh)
# Exit code 0 = everything passed.
# =============================================================================
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ENV_FILE="$ROOT/infra/.env"
export PATH="$PATH:$HOME/.docker/bin"   # Docker Desktop's CLI location on macOS

if [[ ! -f "$ENV_FILE" ]]; then
  echo "Missing infra/.env. Run: make env" >&2
  exit 1
fi
set -a; . "$ENV_FILE"; set +a
U="$POSTGRES_USER"; DB="$POSTGRES_DB"; PW="$POSTGRES_PASSWORD"

passed=0; failed=0
ok()  { printf '  \033[32mPASS\033[0m  %s\n' "$1"; passed=$((passed + 1)); }
bad() { printf '  \033[31mFAIL\033[0m  %s\n' "$1"; [[ -n "${2:-}" ]] && printf '        %s\n' "$2"; failed=$((failed + 1)); }
# check "label" cmd...      -> PASS if cmd succeeds
check() { local l=$1; shift; local o; if o=$("$@" 2>&1); then ok "$l"; else bad "$l" "$(tail -1 <<<"$o")"; fi; }
# refuse "label" cmd...     -> PASS if cmd FAILS (for "this must be rejected")
refuse() { local l=$1; shift; if "$@" >/dev/null 2>&1; then bad "$l" "it was accepted"; else ok "$l"; fi; }

healthy() { [[ "$(docker inspect -f '{{.State.Health.Status}}' "$1" 2>/dev/null)" == healthy ]]; }
psql_in_pg() { docker exec -e PGPASSWORD="$1" uber-postgres psql "$2" -v ON_ERROR_STOP=1 -tAc "$3"; }
kafka() { docker exec uber-kafka "$@"; }

echo "Containers"
for c in uber-postgres uber-postgres-replica uber-payment-simulator uber-pgbouncer uber-redis uber-redis-ratelimit uber-kafka uber-envoy uber-prometheus uber-alertmanager uber-grafana uber-mailpit; do
  check "$c is healthy" healthy "$c"
done
check "uber-jaeger is running" test "$(docker inspect -f '{{.State.Running}}' uber-jaeger 2>/dev/null)" = true
check "uber-ratelimit is running" test "$(docker inspect -f '{{.State.Running}}' uber-ratelimit 2>/dev/null)" = true
check "uber-kafka-init created the topics and exited cleanly" \
  test "$(docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' uber-kafka-init 2>/dev/null)" = "exited 0"

echo "PostgreSQL"
check "answers inside the container (Unix socket)" \
  bash -c "docker exec uber-postgres psql -U '$U' -d '$DB' -tAc 'select 1' | grep -qx 1"
check "stores passwords as SCRAM-SHA-256" \
  bash -c "docker exec uber-postgres psql -U '$U' -d '$DB' -tAc 'show password_encryption' | grep -qx scram-sha-256"
check "network login with the right password works" \
  psql_in_pg "$PW" "host=127.0.0.1 dbname=$DB user=$U" "select 1"
check "refused rows do not end up in the log" \
  bash -c "docker exec uber-postgres psql -U '$U' -d '$DB' -tAc 'show log_error_verbosity' | grep -qx terse"
refuse "network login with a wrong password is rejected" \
  psql_in_pg "wrong-password" "host=127.0.0.1 dbname=$DB user=$U" "select 1"

echo "Read replica (the copy for long lists of the past)"
R="$REPLICATION_PASSWORD"
replica_has() {   # what the main database writes now is in the copy within 5 s
  local at; at=$(docker exec uber-postgres psql -U "$U" -d "$DB" -tAc 'select pg_current_wal_flush_lsn()')
  for _ in $(seq 25); do
    [[ "$(docker exec uber-postgres-replica psql -U "$U" -d "$DB" -tAc "select pg_last_wal_replay_lsn() >= '$at'")" = t ]] && return 0
    sleep 0.2
  done
  return 1
}
check "follows the main database" replica_has
check "PgBouncer reaches it as uber_core_replica" bash -c \
  "docker exec -e PGPASSWORD='$PW' uber-postgres psql 'host=pgbouncer port=5432 dbname=uber_core_replica user=$U' -tAc 'select pg_is_in_recovery()' | grep -qx t"
refuse "nobody can write to it" \
  psql_in_pg "$PW" "host=postgres-replica dbname=$DB user=$U" "create table x()"
refuse "its login cannot open a normal session on the main database" \
  psql_in_pg "$R" "host=postgres dbname=$DB user=uber_replica" "select 1"
check "its port is not published" test -z "$(docker port uber-postgres-replica)"

echo "Payment simulator"
check "refuses calls without the API key" test "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:8095/v1/orders/x)" = 401

echo "PgBouncer (the path the app uses)"
check "login through PgBouncer with the right password works" \
  psql_in_pg "$PW" "host=pgbouncer port=5432 dbname=$DB user=$U" "select 1"
refuse "login through PgBouncer with a wrong password is rejected" \
  psql_in_pg "wrong-password" "host=pgbouncer port=5432 dbname=$DB user=$U" "select 1"
check "pool_mode is transaction" \
  bash -c "docker exec -e PGPASSWORD='$PW' uber-postgres psql 'host=pgbouncer port=5432 dbname=pgbouncer user=$U' -tAc 'SHOW CONFIG' | grep -q '^pool_mode|transaction'"

echo "Redis"
check "PING answers PONG" bash -c "docker exec uber-redis redis-cli PING | grep -qx PONG"
check "the Bloom filter works (BF.ADD / BF.EXISTS)" bash -c \
  "docker exec uber-redis redis-cli BF.ADD check:bf x >/dev/null && docker exec uber-redis redis-cli BF.EXISTS check:bf x | grep -qx 1; rc=\$?; docker exec uber-redis redis-cli DEL check:bf >/dev/null; exit \$rc"
check "maxmemory-policy is noeviction (locks are never silently evicted)" \
  bash -c "docker exec uber-redis redis-cli CONFIG GET maxmemory-policy | grep -qx noeviction"
check "keeps nothing on disk (an old snapshot would bring back signed-out sessions)" \
  bash -c '[ "$(docker exec uber-redis redis-cli CONFIG GET save)" = save ]'

echo "Kafka"
topics=$(kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list 2>/dev/null)
for t in driver.location trip.events trip.events.DLT safety.alerts auth.otp.dispatch; do
  check "topic $t exists" grep -qx "$t" <<<"$topics"
done
check "trip.events keeps 7 days and has 12 partitions" bash -c \
  "docker exec uber-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic trip.events | grep -q 'PartitionCount: 12.*retention.ms=604800000'"
check "driver.location forgets positions after 2 h (a new file every 30 min)" bash -c \
  "docker exec uber-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic driver.location | grep 'PartitionCount: 12' | grep 'retention.ms=7200000' | grep -q 'segment.ms=1800000'"
check "auth.otp.dispatch forgets after 5 min (a new file every minute, checked every minute)" bash -c \
  "docker exec uber-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic auth.otp.dispatch | grep 'PartitionCount: 12' | grep 'retention.ms=300000' | grep -q 'segment.ms=60000' \
   && docker exec uber-kafka /opt/kafka/bin/kafka-configs.sh --bootstrap-server localhost:9092 --describe --entity-type brokers --entity-name 1 --all | grep -q 'log.retention.check.interval.ms=60000'"
check "automatic topic creation is off" bash -c \
  "docker exec uber-kafka /opt/kafka/bin/kafka-configs.sh --bootstrap-server localhost:9092 --describe --entity-type brokers --entity-name 1 --all | grep -q 'auto.create.topics.enable=false'"

echo "Jaeger"
check "UI responds on http://localhost:16686" curl -fsS -o /dev/null http://localhost:16686
check "OTLP/HTTP accepts traces on :4318" bash -c \
  "curl -fsS -o /dev/null -X POST -H 'Content-Type: application/json' -d '{\"resourceSpans\":[]}' http://localhost:4318/v1/traces"

echo "Envoy (the apps' entry point)"
http_code() { curl -s -o /dev/null -w '%{http_code}' "$1"; }
check "admin reports LIVE" bash -c "curl -fsS http://localhost:9901/ready | grep -qx LIVE"
check "unknown paths get 404 from Envoy itself" test "$(http_code http://localhost:8000/)" = 404
check "/actuator is not reachable through the edge" test "$(http_code http://localhost:8000/actuator/health)" = 404
check "the gateway's internal gRPC calls are not reachable through the edge" test \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST http://localhost:8000/dispatch.v1.LocationGatewayService/SyncTripTracking)" = 404
check "an /api/ call without an access token gets 401 UNAUTHENTICATED from Envoy" bash -c \
  "curl -s http://localhost:8000/api/v1/trips/01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218 | grep -q '\"code\":\"UNAUTHENTICATED\"'"
check "the payment provider needs no token (it signs), but /api/v1/webhooks/../me does" bash -c \
  "! curl -s -o /dev/null -D- -X POST http://localhost:8000/api/v1/webhooks/payments | grep -qi '^x-edge-rejected' &&
   curl -s -o /dev/null -D- -X POST --path-as-is http://localhost:8000/api/v1/webhooks/../me | grep -qi '^x-edge-rejected: unauthenticated'"
check "a forged access token gets 401 from Envoy" test \
  "$(curl -s -o /dev/null -w '%{http_code}' -H 'Authorization: Bearer forged.jwt.token' http://localhost:8000/api/v1/trips/01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218)" = 401
check "an unsafe X-Request-Id gets 400 from Envoy" bash -c \
  "[ \"\$(curl -s -o /dev/null -w '%{http_code}' -H 'X-Request-Id: bad id' http://localhost:8000/)\" = 400 ]"
check "closes idle connections to both apps after 60 s, before their servers do (75 s)" bash -c \
  "curl -fsS 'http://localhost:9901/config_dump?resource=static_clusters' | python3 -c '
import json, sys
clusters = {c[\"cluster\"][\"name\"]: c[\"cluster\"] for c in json.load(sys.stdin)[\"configs\"]}
for name in (\"core_platform\", \"location_gateway\"):
    opts = clusters[name][\"typed_extension_protocol_options\"][\"envoy.extensions.upstreams.http.v3.HttpProtocolOptions\"]
    assert opts[\"common_http_protocol_options\"][\"idle_timeout\"] == \"60s\", name
'"
check "circuit breaker pools are loaded (HIGH 192, DEFAULT 64 requests in flight)" bash -c \
  "curl -fsS http://localhost:9901/clusters | grep -qx 'core_platform::high_priority::max_requests::192' && \
   curl -fsS http://localhost:9901/clusters | grep -qx 'core_platform::default_priority::max_requests::64'"

echo "Global rate limit service (reached from inside the Envoy container)"
# The ratelimit image has no shell or curl; Envoy's container has bash, whose
# /dev/tcp can send a plain HTTP request.
rl_get() {
  docker exec uber-envoy bash -c "exec 3<>/dev/tcp/ratelimit/$1 && printf 'GET $2 HTTP/1.1\r\nHost: ratelimit\r\nConnection: close\r\n\r\n' >&3 && timeout 2 cat <&3" | tr -d '\r'
}
rl_healthy() { rl_get 8080 /healthcheck | grep -qx OK; }
rl_rules_loaded() {
  local rules; rules=$(rl_get 6070 /rlconfig)
  grep -q 'route_group_auth.remote_address: unit=MINUTE requests_per_unit=30' <<<"$rules" &&
    grep -q 'route_group_api.user_id: unit=MINUTE requests_per_unit=60' <<<"$rules"
}
check "answers its health check" rl_healthy
check "loaded the rules (30 logins/min per address, 60 calls/min per user)" rl_rules_loaded
check "keeps its counters in its own Redis (redis-ratelimit), not the app's" \
  bash -c "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' uber-ratelimit | grep -qx 'REDIS_URL=redis-ratelimit:6379'"
check "its Redis drops the soonest-expiring counters when full (volatile-ttl)" \
  bash -c "docker exec uber-redis-ratelimit redis-cli CONFIG GET maxmemory-policy | grep -qx volatile-ttl"

echo "OSRM (routes on real roads; asked from inside the Envoy container)"
if [[ -f "$ROOT/infra/osrm/data/map.osrm.properties" ]]; then
  # The numbers are longitude,latitude; at most 1 km to the nearest road.
  osrm_get() {
    docker exec uber-envoy bash -c "exec 3<>/dev/tcp/osrm/5000 && printf 'GET /route/v1/driving/$1?overview=false&radiuses=1000;1000 HTTP/1.0\r\n\r\n' >&3 && timeout 2 cat <&3" | tail -1
  }
  osrm_km() { osrm_get "$1" | python3 -c 'import json, sys; print(round(json.load(sys.stdin)["routes"][0]["distance"] / 1000))'; }
  check "uber-osrm is healthy" healthy uber-osrm
  check "MG Road to the airport is 30 to 40 km by road" bash -c "(( $(osrm_km '77.5946,12.9716;77.7066,13.1989' || echo 0) / 10 == 3 ))"
  check "a pickup in Delhi has no road nearby on this map" bash -c "grep -q NoSegment <<<'$(osrm_get '77.2090,28.6139;77.7066,13.1989')'"
  check "its port is not published" test -z "$(docker port uber-osrm)"
  # After the two routes above: OSRM logs every request, positions included, unless told not to.
  check "it does not log where people go" bash -c "! docker logs uber-osrm 2>&1 | grep -q '/route/v1'"
else
  printf '  \033[33mSKIP\033[0m  no map yet: core-platform estimates distances (make osrm-map)\n'
fi

echo "Monitoring"
M="$MONITOR_DB_PASSWORD"
refuse "the exporters' database login cannot read a table" \
  psql_in_pg "$M" "host=127.0.0.1 dbname=$DB user=uber_monitor" "select count(*) from users"
refuse "... nor create one" psql_in_pg "$M" "host=127.0.0.1 dbname=$DB user=uber_monitor" "create table x()"
check "... but reads statistics" bash -c \
  "docker exec -e PGPASSWORD='$M' uber-postgres psql 'host=127.0.0.1 dbname=$DB user=uber_monitor' -tAc \"select pg_has_role('pg_monitor','member')\" | grep -qx t"
refuse "... and cannot pause PgBouncer" psql_in_pg "$M" "host=pgbouncer port=5432 dbname=pgbouncer user=uber_monitor" "PAUSE"
while read -r result what; do
  case $result in ok) ok "$what" ;; *) bad "$what" ;; esac
done < <(python3 "$ROOT/scripts/monitoring/check-live.py" 2>&1 || echo "bad check-live.py failed")

echo "Ports on your Mac"
for p in 5432 6432 6379 8095 9092 4317 4318 16686 8000 9901 3000 9090 9093 8025; do
  check "localhost:$p is reachable" nc -z -G 2 127.0.0.1 "$p"
done
check "no port is published beyond 127.0.0.1" bash -c \
  "! docker ps --filter name=uber- --format '{{.Ports}}' | tr ',' '\n' | grep -E '(0\.0\.0\.0|\[::\]):[0-9]+->' "

echo
if (( failed == 0 )); then
  printf '\033[32mAll %d checks passed.\033[0m\n' "$passed"
else
  printf '\033[31m%d failed\033[0m, %d passed.\n' "$failed" "$passed"
  exit 1
fi
