#!/usr/bin/env bash
# =============================================================================
# core-once.sh VARIABLE...: runs core-platform once, without its background work, with these
# variables of the environment, and ends. For work on the server that no request can do:
# creating an admin, a new password for one, sending dead letters back.
#
# With the production profile it is the same image with the same settings. Else it is
# built from the source, like `make core-run`.
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
export SERVER_PORT=0 MANAGEMENT_SERVER_PORT=0 LOGGING_LEVEL_ROOT=WARN UBER_BACKGROUNDWORK=false
pass=(-e SERVER_PORT -e MANAGEMENT_SERVER_PORT -e LOGGING_LEVEL_ROOT -e UBER_BACKGROUNDWORK)
for name in "$@"; do pass+=(-e "$name"); done

image=$(docker inspect -f '{{.Config.Image}}' uber-core-platform 2>/dev/null || true)
if [[ $image = */core-platform:* ]]; then
  STAND_INS=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' uber-core-platform | sed -n 's/^SPRING_PROFILES_ACTIVE=stand-ins-//p')
  export STAND_INS IMAGES="${image%/core-platform:*}" VERSION="${image##*:}"
  exec docker compose -f infra/docker-compose.yml -f infra/docker-compose.prod.yml run --rm --no-deps -T "${pass[@]}" core-platform
fi
exec docker run --rm -v "$PWD":/repo -w /repo/services/core-platform -v uber-m2:/root/.m2 -v uber-target-core-once:/repo/services/core-platform/target \
  --network uber-platform_uber-net -v uber-platform_tls_core_platform:/tls:ro \
  -e SPRING_PROFILES_ACTIVE=local -e REDIS_HOST=redis -e KAFKA_BROKERS=kafka:29092 -e DB_REPLICA_URL= \
  -e DB_URL=jdbc:postgresql://pgbouncer:5432/uber_core -e FLYWAY_URL=jdbc:postgresql://postgres:5432/uber_core \
  "${pass[@]}" "$(sed -n 's/^FROM \(maven:[^ ]*\).*/\1/p' services/core-platform/Dockerfile)" mvn -B -ntp -q spring-boot:run
