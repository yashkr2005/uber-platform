#!/usr/bin/env bash
# =============================================================================
# renew-certificates.sh: replaces certificates that have less than 30 days left, and makes
# every program use its new one. Does nothing to the others, so it may run as often as you
# like. On a server, once a week (crontab):
#
#   17 4 * * 1  cd /opt/uber-platform && make certs-renew
#
# Envoy, core-platform and location-gateway see new files by themselves. Postgres, PgBouncer
# and Redis have to be told, and nobody's connection is cut. Kafka and its exporter are
# restarted: some seconds, in which events wait in the outbox and positions in memory.
#
# CERT_RENEW_DAYS=91 renews all of them now (after a key was seen by somebody, or to try it).
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"

runs() { [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ]]; }

out=$(COMPOSE_IGNORE_ORPHANS=1 docker compose -f infra/docker-compose.yml run --rm --no-deps -T -e CERT_RENEW_DAYS certs)
echo "$out"
new=$(sed -n 's/^\(.*\): new, for .*/\1/p' <<<"$out")
for service in $new; do
  runs "uber-$service" || continue
  case $service in
    postgres|postgres-replica|pgbouncer)
      docker kill --signal HUP "uber-$service" >/dev/null ;;   # reads its settings and files again
    redis)
      # Setting it to what it is makes Redis read the file.
      scripts/dev/redis.sh CONFIG SET tls-cert-file /tls/tls.crt tls-key-file /tls/tls.key ;;
    kafka|kafka-exporter)
      docker restart "uber-$service" >/dev/null ;;
  esac
  echo "$service uses its new certificate"
done
[[ -n $new ]] || echo "Nothing to do."
