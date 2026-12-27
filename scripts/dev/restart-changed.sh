#!/usr/bin/env bash
# =============================================================================
# restart-changed.sh: restarts the containers that read their configuration
# file only when they start, if that file is newer than the running container.
# Docker Compose does not notice such a change: `make up` said "healthy" while
# Envoy still used yesterday's rules. Part of `make up`.
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export PATH="$PATH:$HOME/.docker/bin"   # Docker Desktop's CLI location on macOS

while read -r container file; do
  started=$(docker inspect -f '{{.State.StartedAt}}' "$container" 2>/dev/null) || continue
  if python3 - "$started" "$ROOT/$file" <<'PY'
import datetime, os, sys
started = datetime.datetime.strptime(sys.argv[1][:19] + "+0000", "%Y-%m-%dT%H:%M:%S%z").timestamp()
sys.exit(0 if os.path.getmtime(sys.argv[2]) > started else 1)
PY
  then
    # A mistake in the new file must not end the Envoy that still works with the old one.
    if [[ "$container" == uber-envoy ]] && ! wrong=$(docker run --rm --network none -v "$ROOT/infra/envoy:/etc/envoy:ro" \
        "$(docker inspect -f '{{.Config.Image}}' uber-envoy)" envoy --mode validate -c /etc/envoy/envoy.yaml --log-level error 2>&1); then
      printf '%s is not valid; Envoy goes on with the one it has:\n%s\n' "$file" "$wrong" >&2
      exit 1
    fi
    echo "$file has changed: restarting $container"
    docker restart "$container" >/dev/null
    for _ in $(seq 1 30); do
      [[ "$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}healthy{{end}}' "$container")" == healthy ]] && break
      sleep 1
    done
  fi
done <<'EOF_LIST'
uber-envoy infra/envoy/envoy.yaml
uber-envoy infra/envoy/tls/own-certificate.yaml
uber-envoy infra/envoy/tls/our-authority.yaml
uber-redis infra/redis/start.sh
uber-redis infra/redis/users.acl
uber-alertmanager infra/alertmanager/start.sh
uber-alertmanager infra/alertmanager/alertmanager.yml
uber-ratelimit infra/ratelimit/config/uber-edge.yaml
uber-postgres infra/pg_hba.conf
uber-postgres-replica infra/pg_hba.conf
uber-postgres-replica infra/postgres/start-replica.sh
uber-pgbouncer infra/pgbouncer.ini
uber-payment-simulator services/core-platform/src/test/java/com/uber/support/PaymentSimulator.java
uber-osrm infra/osrm/data/map.osrm.properties
EOF_LIST
