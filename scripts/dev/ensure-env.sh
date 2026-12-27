#!/usr/bin/env bash
# =============================================================================
# ensure-env.sh: creates infra/.env on first use and adds any secret a later day
# introduced, without changing secrets that already exist. Values are random and
# generated on this machine; they are never printed.
#
# Usage: make env      (also run by `make up`)
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ENV_FILE="$ROOT/infra/.env"
umask 077   # files created here are readable by you only

if [[ ! -f "$ENV_FILE" ]]; then
  sed "s/change-me/$(openssl rand -hex 16)/" "$ROOT/infra/.env.example" > "$ENV_FILE"
  echo "Created infra/.env"
fi

# add KEY VALUE: sets KEY only if it is missing or empty.
add() {
  local key=$1 value=$2
  if ! grep -q "^${key}=." "$ENV_FILE"; then
    grep -v "^${key}=" "$ENV_FILE" > "$ENV_FILE.tmp" || true
    printf '%s=%s\n' "$key" "$value" >> "$ENV_FILE.tmp"
    mv "$ENV_FILE.tmp" "$ENV_FILE"
    echo "Added $key to infra/.env"
  fi
}

# Day 24: this key can be changed now and has its number elsewhere. Same value, new name.
if grep -q '^AUTH_PII_KEY_V1=.' "$ENV_FILE" && ! grep -q '^AUTH_PII_KEY=.' "$ENV_FILE"; then
  grep -v '^AUTH_PII_KEY=' "$ENV_FILE" | sed 's/^AUTH_PII_KEY_V1=/AUTH_PII_KEY=/' > "$ENV_FILE.tmp"
  mv "$ENV_FILE.tmp" "$ENV_FILE"
  echo "Renamed AUTH_PII_KEY_V1 to AUTH_PII_KEY in infra/.env"
fi

# Day 8: account and token secrets (see services/core-platform application.yml).
add AUTH_PHONE_PEPPER "$(openssl rand -base64 32)"
add AUTH_PII_KEY "$(openssl rand -base64 32)"
add AUTH_JWT_PRIVATE_KEY "$(openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null \
  | openssl pkcs8 -topk8 -nocrypt -outform DER | openssl base64 -A)"
# Cloudflare's public test secret: accepts every token. Replace it in production.
add TURNSTILE_SECRET "1x0000000000000000000000000000000AA"

# Day 13: the exporters' read-only database login and Grafana's admin user.
add MONITOR_DB_PASSWORD "$(openssl rand -hex 24)"
add GRAFANA_ADMIN_PASSWORD "$(openssl rand -hex 12)"

# Day 16: what core-platform presents to location-gateway's gRPC server.
add GATEWAY_GRPC_TOKEN "$(openssl rand -hex 32)"

# Day 18: signs prices, so that riders cannot change them.
add QUOTE_SIGNING_KEY "$(openssl rand -base64 32)"

# Day 20: the ride PINs are calculated with it.
add RIDE_PIN_KEY "$(openssl rand -base64 32)"

# Day 22: payments, and the login of the read replica.
add PAYMENT_API_KEY "$(openssl rand -hex 24)"
add PAYMENT_WEBHOOK_SECRET "$(openssl rand -hex 32)"
add REPLICATION_PASSWORD "$(openssl rand -hex 24)"

# Day 24: logins with only the rights each service needs (infra/postgres/app-role.sql,
# infra/redis/users.acl). Kafka needs none: it knows its clients by their certificates.
add APP_DB_PASSWORD "$(openssl rand -hex 24)"
for user in ADMIN CORE GATEWAY MONITOR LIMITS; do
  add "REDIS_PASSWORD_$user" "$(openssl rand -hex 24)"
done

# Day 25: the login of the backups (infra/postgres/backup.sh).
add BACKUP_DB_PASSWORD "$(openssl rand -hex 24)"

chmod 600 "$ENV_FILE"
