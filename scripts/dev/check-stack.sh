#!/usr/bin/env bash
# =============================================================================
# check-stack.sh: proves every service of the stack is up AND doing its job (logins,
# topics, rules, ports), not just that containers exist. Works for both profiles: the
# laptop's (make up) and production (make prod-up), where hardly anything has a port. So
# it asks from inside the containers. Who may do what is checked by `make audit`.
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
set -a
# shellcheck source=/dev/null  # not in Git
. "$ENV_FILE"
set +a
U="$POSTGRES_USER"; DB="$POSTGRES_DB"; PW="$POSTGRES_PASSWORD"

passed=0; failed=0
ok()  { printf '  \033[32mPASS\033[0m  %s\n' "$1"; passed=$((passed + 1)); }
bad() { printf '  \033[31mFAIL\033[0m  %s\n' "$1"; [[ -n "${2:-}" ]] && printf '        %s\n' "$2"; failed=$((failed + 1)); }
# check "label" cmd...      -> PASS if cmd succeeds
check() { local l=$1; shift; local o; if o=$("$@" 2>&1); then ok "$l"; else bad "$l" "$(tail -1 <<<"$o")"; fi; }
# refuse "label" cmd...     -> PASS if cmd FAILS (for "this must be rejected")
refuse() { local l=$1; shift; if "$@" >/dev/null 2>&1; then bad "$l" "it was accepted"; else ok "$l"; fi; }

exists()  { docker inspect "$1" >/dev/null 2>&1; }
healthy() { [[ "$(docker inspect -f '{{.State.Health.Status}}' "$1" 2>/dev/null)" == healthy ]]; }
running() { [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" == true ]]; }
ended()   { [[ "$(docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' "$1" 2>/dev/null)" == "exited 0" ]]; }

PRODUCTION=; [[ "$(docker inspect -f '{{.Config.Image}}' uber-core-platform 2>/dev/null)" == */core-platform:* ]] && PRODUCTION=yes
STAND_INS=yes; [[ -n $PRODUCTION ]] && ! running uber-payment-simulator && STAND_INS=

# psql over the network, encrypted: PASSWORD "connection" "query"
TLS="sslmode=verify-full sslrootcert=/tls/ca.crt"
sql() { docker exec -e PGPASSWORD="$1" uber-postgres psql "$2 $TLS" -v ON_ERROR_STOP=1 -tAc "$3"; }
own() { docker exec "${2:-uber-postgres}" psql -U "$U" -d "$DB" -tAc "$1"; }   # inside its container, without a password
redis() { "$ROOT/scripts/dev/redis.sh" "$@" </dev/null; }
kafka() { docker exec uber-kafka "/opt/kafka/bin/$1.sh" --bootstrap-server localhost:9092 --command-config /client.properties "${@:2}"; }
# inside CONTAINER HOST PORT PATH: the body of a plain HTTP answer. These images have no curl, but bash's /dev/tcp.
inside() {
  docker exec "$1" bash -c "exec 3<>/dev/tcp/$2/$3 && printf 'GET $4 HTTP/1.1\r\nHost: $2\r\nConnection: close\r\n\r\n' >&3 && timeout 4 cat <&3" | python3 -c '
import sys
head, _, body = sys.stdin.buffer.read().partition(b"\r\n\r\n")
if b"chunked" in head.lower():
    out = b""
    while body:
        size, _, body = body.partition(b"\r\n")
        n = int(size or b"0", 16)
        if n == 0: break
        out, body = out + body[:n], body[n + 2:]
    body = out
sys.stdout.buffer.write(body)
sys.exit(0 if b" 200 " in head.split(b"\r\n")[0] else 1)'
}
# The apps' way in: HTTPS, and only for who has our authority's certificate can it be checked.
CA=$(mktemp); trap 'rm -f "$CA"' EXIT
docker exec uber-envoy cat /tls/ca.crt > "$CA" 2>/dev/null
EDGE="https://localhost:$(docker port uber-envoy 8443 2>/dev/null | head -1 | sed 's/.*://')"
edge() { curl -s --max-time 5 --cacert "$CA" "$@"; }
code() { edge -o /dev/null -w '%{http_code}' "$@"; }
is() { [[ "$1" == "$2" ]] || { echo "got \"$1\", not \"$2\""; return 1; }; }
has() { grep -q -- "$1" <<<"$2" || { echo "no \"$1\" in: $(head -c 200 <<<"$2")"; return 1; }; }

echo "Containers (${PRODUCTION:+production }profile${PRODUCTION:+, ${STAND_INS:+with }${STAND_INS:-without}${STAND_INS:+} stand-ins})" | sed 's/with yes/with/'
for c in postgres postgres-replica postgres-backup pgbouncer redis redis-ratelimit kafka envoy prometheus alertmanager grafana; do
  check "uber-$c is healthy" healthy "uber-$c"
done
[[ -n $STAND_INS ]] && for c in payment-simulator mailpit; do check "uber-$c is healthy (a stand-in)" healthy "uber-$c"; done
[[ -n $PRODUCTION ]] && for c in core-platform location-gateway; do check "uber-$c is healthy" healthy "uber-$c"; done
for c in jaeger ratelimit; do check "uber-$c is running" running "uber-$c"; done
for c in certs db-roles kafka-init ${PRODUCTION:+core-migrate}; do check "uber-$c did its work and ended" ended "uber-$c"; done

echo "PostgreSQL"
check "answers inside the container (Unix socket)" is "$(own 'select 1')" 1
check "stores passwords as SCRAM-SHA-256" is "$(own 'show password_encryption')" scram-sha-256
check "network login with the right password works" sql "$PW" "host=127.0.0.1 dbname=$DB user=$U" "select 1"
refuse "network login with a wrong password is rejected" sql wrong-password "host=127.0.0.1 dbname=$DB user=$U" "select 1"
check "refused rows do not end up in the log" is "$(own 'show log_error_verbosity')" terse

echo "Read replica (the copy for long lists of the past)"
replica_has() {   # what the main database writes now is in the copy within 5 s
  local at; at=$(own 'select pg_current_wal_flush_lsn()')
  for _ in $(seq 25); do
    [[ "$(own "select pg_last_wal_replay_lsn() >= '$at'" uber-postgres-replica)" = t ]] && return 0
    sleep 0.2
  done
  return 1
}
check "follows the main database" replica_has
check "PgBouncer reaches it as uber_core_replica" is \
  "$(sql "$APP_DB_PASSWORD" "host=pgbouncer port=5432 dbname=uber_core_replica user=uber_app" 'select pg_is_in_recovery()')" t
refuse "nobody can write to it" sql "$PW" "host=postgres-replica dbname=$DB user=$U" "create table x()"

echo "Backups"
backup_has() {   # what the main database writes now is saved within 5 s
  local at; at=$(own 'select pg_current_wal_flush_lsn()')
  for _ in $(seq 25); do
    [[ "$(own "select flush_lsn >= '$at' from pg_stat_replication where application_name = 'uber_backup'")" = t ]] && return 0
    sleep 0.2
  done
  return 1
}
proven() {       # the first one is made within a minute after the first start
  for _ in $(seq 120); do
    [[ "$(own "select restored_at > now() - interval '26 hours' from backups order by name desc limit 1")" = t ]] && return 0
    sleep 0.5
  done
  docker logs --tail 5 uber-postgres-backup 2>&1; return 1
}
check "every change of the database is saved at once" backup_has
if [[ -n "$(own "select to_regclass('backups')")" ]]; then
  check "the newest copy is of today, and it has been restored to see that it works" proven
else
  printf '  \033[33mSKIP\033[0m  no copy yet: core-platform has not created the tables (make core-run)\n'
fi

echo "PgBouncer (the path the app uses)"
P="host=pgbouncer port=5432"
check "login through PgBouncer with the right password works" sql "$APP_DB_PASSWORD" "$P dbname=$DB user=uber_app" "select 1"
refuse "login through PgBouncer with a wrong password is rejected" sql wrong-password "$P dbname=$DB user=uber_app" "select 1"
check "pool_mode is transaction" has '^pool_mode|transaction' "$(sql "$MONITOR_DB_PASSWORD" "$P dbname=pgbouncer user=uber_monitor" 'SHOW CONFIG')"

echo "Redis"
check "PING answers PONG" is "$(redis PING)" PONG
bloom() { redis BF.ADD check:bf x >/dev/null; local there; there=$(redis BF.EXISTS check:bf x); redis UNLINK check:bf >/dev/null; is "$there" 1; }
check "the Bloom filter works (BF.ADD / BF.EXISTS)" bloom
check "maxmemory-policy is noeviction (locks are never silently evicted)" has noeviction "$(redis CONFIG GET maxmemory-policy)"
check "keeps nothing on disk (an old snapshot would bring back signed-out sessions)" is "$(redis CONFIG GET save)" save

echo "Kafka"
topics=$(kafka kafka-topics --describe 2>/dev/null | grep PartitionCount)
broker=$(docker exec uber-kafka /opt/kafka/bin/kafka-configs.sh --bootstrap-server localhost:9092 --command-config /client.properties --describe --entity-type brokers --entity-name 1 --all 2>/dev/null)
topic() {   # NAME SETTING...: exists with 12 partitions and these settings
  local line; line=$(grep "Topic: $1[[:space:]]" <<<"$topics")
  for want in "PartitionCount: 12" "${@:2}"; do has "$want" "$line" || return 1; done
}
check "trip.events keeps 7 days" topic trip.events retention.ms=604800000
check "trip.events.DLT keeps 14 days" topic trip.events.DLT retention.ms=1209600000
check "safety.alerts keeps 30 days" topic safety.alerts retention.ms=2592000000
check "driver.location forgets positions after 2 h (a new file every 30 min)" topic driver.location retention.ms=7200000 segment.ms=1800000
check "auth.otp.dispatch forgets after 5 min (a new file every minute)" topic auth.otp.dispatch retention.ms=300000 segment.ms=60000
check "... and Kafka looks every minute" has log.retention.check.interval.ms=60000 "$broker"
check "automatic topic creation is off" has auto.create.topics.enable=false "$broker"
check "its events are in its volume, not in the container, which an update throws away" has trip.events-0 "$(docker run --rm --network none -v uber-platform_kafka_data:/data:ro "$(docker inspect -f '{{.Config.Image}}' uber-kafka)" ls /data)"

echo "Envoy (the apps' entry point)"
check "admin reports LIVE" has LIVE "$(inside uber-envoy 127.0.0.1 9901 /ready)"
check "HTTPS with a certificate of our authority" edge -o /dev/null "$EDGE/"
check "unknown paths get 404 from Envoy itself" is "$(code "$EDGE/")" 404
check "/actuator is not reachable through the edge" is "$(code "$EDGE/actuator/health")" 404
check "the gateway's internal gRPC calls are not reachable through the edge" is "$(code -X POST "$EDGE/dispatch.v1.LocationGatewayService/SyncTripTracking")" 404
TRIP="$EDGE/api/v1/trips/01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218"
check "an /api/ call without an access token gets 401 UNAUTHENTICATED from Envoy" has '"code":"UNAUTHENTICATED"' "$(edge "$TRIP")"
check "a forged access token gets 401 from Envoy" is "$(code -H 'Authorization: Bearer forged.jwt.token' "$TRIP")" 401
refuse "the payment provider needs no token (it signs) ..." grep -qi '^x-edge-rejected' <<<"$(edge -o /dev/null -D- -X POST "$EDGE/api/v1/webhooks/payments")"
# The provider's stand-in comes in unencrypted, on :8000. 401 is core-platform's answer to a wrong signature.
inner_door() {
  docker exec uber-envoy bash -c "exec 3<>/dev/tcp/127.0.0.1/8000 && printf 'POST /api/v1/webhooks/payments HTTP/1.1\r\nHost: envoy\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}' >&3 && timeout 4 head -1 <&3" | tr -d '\r'
}
[[ -n $PRODUCTION ]] && check "... and its messages reach core-platform, which refuses a forged one" is "$(inner_door)" "HTTP/1.1 401 Unauthorized"
check "... but /api/v1/webhooks/../me does" has 'x-edge-rejected: unauthenticated' "$(edge -o /dev/null -D- -X POST --path-as-is "$EDGE/api/v1/webhooks/../me" | tr 'A-Z' 'a-z')"
check "an unsafe X-Request-Id gets 400 from Envoy" is "$(code -H 'X-Request-Id: bad id' "$EDGE/")" 400
idle() {
  inside uber-envoy 127.0.0.1 9901 '/config_dump?resource=static_clusters' | python3 -c '
import json, sys
clusters = {c["cluster"]["name"]: c["cluster"] for c in json.load(sys.stdin)["configs"]}
for name in ("core_platform", "location_gateway"):
    opts = clusters[name]["typed_extension_protocol_options"]["envoy.extensions.upstreams.http.v3.HttpProtocolOptions"]
    assert opts["common_http_protocol_options"]["idle_timeout"] == "60s", name'
}
check "closes idle connections to both apps after 60 s, before their servers do (75 s)" idle
clusters=$(inside uber-envoy 127.0.0.1 9901 /clusters)
check "circuit breaker pools are loaded (HIGH 192 requests in flight ...)" has '^core_platform::high_priority::max_requests::192' "$clusters"
check "... DEFAULT 64" has '^core_platform::default_priority::max_requests::64' "$clusters"

echo "Global rate limit service"
rules=$(inside uber-envoy ratelimit 6070 /rlconfig)
check "answers its health check" has OK "$(inside uber-envoy ratelimit 8080 /healthcheck)"
check "loaded the rules (30 logins/min per address ...)" has 'route_group_auth.remote_address: unit=MINUTE requests_per_unit=30' "$rules"
check "... 600 refreshes/min per address" has 'route_group_session.remote_address: unit=MINUTE requests_per_unit=600' "$rules"
check "... 60 calls/min per user" has 'route_group_api.user_id: unit=MINUTE requests_per_unit=60' "$rules"
asked() { inside uber-envoy 127.0.0.1 9901 '/stats?filter=core_platform.ratelimit.ok' | awk '{ n += $NF } END { print n + 0 }'; }
before=$(asked); code -X POST -H 'Content-Type: application/json' -d '{}' "$EDGE/api/v1/auth/login" >/dev/null
check "Envoy asks it about a login" test "$(asked)" -gt "$before"
check "keeps its counters in its own Redis (redis-ratelimit), not the app's" \
  has '^REDIS_URL=redis-ratelimit:6379' "$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' uber-ratelimit)"
check "its Redis drops the soonest-expiring counters when full (volatile-ttl)" \
  has volatile-ttl "$(docker exec -e REDISCLI_AUTH="$REDIS_PASSWORD_LIMITS" uber-redis-ratelimit redis-cli CONFIG GET maxmemory-policy)"

echo "OSRM (routes on real roads)"
if [[ -f "$ROOT/infra/osrm/data/map.osrm.properties" ]]; then
  # The numbers are longitude,latitude; at most 1 km to the nearest road.
  osrm() { inside uber-osrm 127.0.0.1 5000 "/route/v1/driving/$1?overview=false&radiuses=1000;1000"; }
  km=$(osrm '77.5946,12.9716;77.7066,13.1989' | python3 -c 'import json, sys; print(round(json.load(sys.stdin)["routes"][0]["distance"] / 1000))')
  check "uber-osrm is healthy" healthy uber-osrm
  check "MG Road to the airport is 30 to 40 km by road" test "$((${km:-0} / 10))" = 3
  check "a pickup in Delhi has no road nearby on this map" has NoSegment "$(osrm '77.2090,28.6139;77.7066,13.1989')"
  # After the two routes above: OSRM logs every request, positions included, unless told not to.
  refuse "it does not log where people go" grep -q '/route/v1' <<<"$(docker logs uber-osrm 2>&1)"
else
  printf '  \033[33mSKIP\033[0m  no map yet: core-platform estimates distances (make osrm-map)\n'
fi

echo "Monitoring"
if [[ -n "$(own "select to_regclass('backups')")" ]]; then
  runbook_queries() { python3 "$ROOT/scripts/monitoring/runbooks.py" --sql | docker exec -i uber-postgres psql -U "$U" -d "$DB" -Xq -v ON_ERROR_STOP=1 >/dev/null; }
  check "every query in the runbooks works on this database" runbook_queries
fi
check "Jaeger's page answers" inside uber-envoy jaeger 16686 /
while read -r result what; do
  case $result in ok) ok "$what" ;; *) bad "$what" ;; esac
done < <(python3 "$ROOT/scripts/monitoring/check-live.py" 2>&1 || echo "bad check-live.py failed")

echo "Ports of this machine"
published=$(docker ps --filter name=uber- --format '{{.Ports}}' | tr ',' '\n' | grep -oE '[^ ]+:[0-9]+->' | sed 's/->//' | sort -u)
if [[ -n $PRODUCTION ]]; then
  expected=("${EDGE##*:}" 3000); [[ -n $STAND_INS ]] && expected+=(8025)
  check "nothing but Envoy's HTTPS${STAND_INS:+, the stand-in inbox} and Grafana has one" is \
    "$(sed 's/.*://' <<<"$published" | sort -un | xargs)" "$(printf '%s\n' "${expected[@]}" | sort -un | xargs)"
else
  for p in 5432 6432 6379 8095 9092 4317 4318 16686 8000 8443 9901 3000 9090 9093 8025; do
    check "localhost:$p is reachable" nc -z -w 2 127.0.0.1 "$p"
  done
fi
check "none is open beyond this machine${PUBLIC_ADDRESS:+, except Envoy on $PUBLIC_ADDRESS}" is \
  "$(grep -v '^127\.0\.0\.1:' <<<"$published" | grep -v "^${PUBLIC_ADDRESS:-127.0.0.1}:${EDGE##*:}\$")" ""

echo
if (( failed == 0 )); then
  printf '\033[32mAll %d checks passed.\033[0m\n' "$passed"
else
  printf '\033[31m%d failed\033[0m, %d passed.\n' "$failed" "$passed"
  exit 1
fi
