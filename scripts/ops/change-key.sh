#!/usr/bin/env bash
# =============================================================================
# change-key.sh: changes one of the secret keys while people use the app (docs/KEYS.md).
# Run it three times, and start the services again after each time:
#
#   1. a new key is made. It is accepted, but not used yet
#   2. the new one is used; the old one is still accepted
#   3. the old one is removed, once nothing needs it any more
#
# Between two steps every pod must have what the step before has written: that is why there
# are three and not one. Changes infra/.env only, and never prints a key.
#
# Usage: make key-change KEY=jwt|pii|quote|pin|webhook|gateway
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
umask 077
FILE=${ENV_FILE:-infra/.env}

get() { sed -n "s/^$1=//p" "$FILE" | tail -1; }
set_to() {   # NAME VALUE. Read from the environment, so that no key is in the list of processes.
  NAME=$1 VALUE=$2 awk 'BEGIN { n = ENVIRON["NAME"]; v = ENVIRON["VALUE"] }
    index($0, n "=") == 1 { if (!done && v != "") print n "=" v; done = 1; next } { print } END { if (!done && v != "") print n "=" v }' "$FILE" > "$FILE.tmp"
  mv "$FILE.tmp" "$FILE"
}
random() { openssl rand -base64 32; }
rsa() { openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -outform DER | openssl base64 -A; }
hex() { openssl rand -hex 32; }
no() { echo "$*" >&2; exit 1; }

# When the service on this computer started, in seconds since 1970. Empty when it does not run.
started() {
  docker inspect -f '{{if .State.Running}}{{.State.StartedAt}}{{end}}' "$1" 2>/dev/null |
    python3 -c 'import sys, datetime as d; t = sys.stdin.read().strip(); print(int(d.datetime.fromisoformat(t[:19] + "+00:00").timestamp()) if t else "")'
}

# wait: how long after step 2 something made with the old key may still come back.
# known: how long before step 2 the new key must have been there for all who check with it.
# Both count from the moment the services started with the step before, not from when it was written.
# holders: the services that are given this key and must start again to know a new one.
known=0 holders=uber-core-platform
case "${1:-}" in
  jwt)     in_use=AUTH_JWT_PRIVATE_KEY   other=AUTH_JWT_OTHER_KEYS           make=rsa    wait=20  what="access tokens (15 minutes)" known=7 ;;   # Envoy asks for the public keys every 5 minutes
  pii)     in_use=AUTH_PII_KEY           other=AUTH_PII_OTHER_KEYS           make=random wait=0   what="phone numbers and mail addresses" ;;
  quote)   in_use=QUOTE_SIGNING_KEY      other=QUOTE_OTHER_KEYS              make=random wait=5   what="prices people are looking at (3 minutes)" ;;
  pin)     in_use=RIDE_PIN_KEY           other=RIDE_PIN_OTHER_KEYS           make=random wait=120 what="PINs of rides that have not begun yet" ;;
  webhook) in_use=PAYMENT_WEBHOOK_SECRET other=PAYMENT_WEBHOOK_OTHER_SECRETS make=hex    wait=15  what="messages of the payment provider" ;;
  gateway) in_use=GATEWAY_GRPC_TOKEN     other=GATEWAY_GRPC_TOKEN_BEFORE     make=hex    wait=0   what="calls to location-gateway" holders="uber-location-gateway uber-core-platform" ;;
  pepper)  no "The pepper cannot be changed: phone numbers are found by what was calculated with it (docs/KEYS.md)" ;;
  *)       no "Usage: make key-change KEY=jwt|pii|quote|pin|webhook|gateway" ;;
esac
[[ -f $FILE && -n $(get $in_use) ]] || no "$in_use is not in $FILE: run make env"
state=KEY_CHANGE_$(tr '[:lower:]' '[:upper:]' <<<"$1")
IFS=: read -r step at <<<"$(get "$state"):"

# The gateway only checks its token, core-platform only sends it. So the gateway takes both at once and step 1 is not needed.
[[ $1 = gateway && -z $step ]] && step=1 && set_to $other "$($make)"

if [[ -n $step && -n $at ]]; then
  for service in $holders; do
    began=$(started $service)
    [[ -n $began ]] || no "$service is not running, so nobody can tell whether it knows step $step. Start it first"
    ((began >= at)) || no "$service has not been started again since step $step: make prod-up, or make core-run and make gateway-run"
    ((began <= ${since:-0})) || since=$began
  done
fi

case "$step" in
  "")
    [[ -z $(get $other) ]] || no "$other is not empty, although no change of this key was begun. Look at it first"
    set_to $other "$($make)"
    set_to "$state" "1:$(date +%s)"
    echo "Step 1 of 3: a new key is accepted for $what, and not used yet."
    [[ $1 != webhook ]] || echo "Give the provider the new secret ($other in $FILE) once the services run with it."
    ;;
  1)
    left=$((${since:-0} + known * 60 - $(date +%s)))
    ((left <= 0)) || no "Too early by $((left / 60 + 1)) minutes: Envoy does not know the new key yet and would refuse what is signed with it"
    old=$(get $in_use)
    set_to $in_use "$(get $other)"
    set_to $other "$old"
    if [[ $1 = pii ]]; then version=$(get AUTH_PII_KEY_VERSION); set_to AUTH_PII_KEY_VERSION $((${version:-1} + 1)); fi
    set_to "$state" "2:$(date +%s)"
    echo "Step 2 of 3: the new key is used for $what; the old one is still accepted."
    [[ $1 != gateway ]] || echo "Start location-gateway first, then core-platform."
    ;;
  2)
    left=$((since + wait * 60 - $(date +%s)))
    ((left <= 0)) || no "Too early by $((left / 60 + 1)) minutes: the old key is still needed for $what"
    if [[ $1 = pii ]]; then
      users=$(docker exec -i uber-postgres psql -XAt -v ON_ERROR_STOP=1 -U "$(get POSTGRES_USER)" -d "$(get POSTGRES_DB)" -v v="$(get AUTH_PII_KEY_VERSION)" -f - <<<"SELECT count(*) FROM users WHERE pii_key_version <> :v") ||
        no "Postgres must run: the old key can go only when nobody needs it any more"
      [[ -n $users ]] || no "Postgres gave no answer, so nobody knows who still needs the old key"
      [[ $users = 0 ]] || no "$users users still need the old key. core-platform writes them again by itself, some thousands a minute (dashboard 13)"
    fi
    set_to $other ""
    set_to "$state" ""
    echo "Step 3 of 3: the old key for $what is gone. It is still in every backup of $FILE."
    ;;
esac
chmod 600 "$FILE"
echo "Now start the services again: make prod-up, or make core-run and make gateway-run"
