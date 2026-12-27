#!/usr/bin/env bash
# =============================================================================
# prod-refuses.sh: proves that the production profile does not start as long as something
# only pretends to work: a CAPTCHA key that accepts everybody, codes that go into a list
# instead of a text message, a payment provider that moves no money, alerts nobody gets.
# Everything would look fine, and that is the danger.
#
# The settings are those of infra/.env as `make env` writes it. With a real key for all of
# them this script fails, and rightly: then production has everything it needs.
#
# Usage: make prod-refuses
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin" STAND_INS=no
compose() { docker compose -f infra/docker-compose.yml -f infra/docker-compose.prod.yml "$@"; }

# refuses SERVICE TEXT: ends by itself, not with 0, and says why.
refuses() {
  local out code=0
  out=$(compose run --rm --no-deps -T "$1" 2>&1 </dev/null) || code=$?
  if [[ $code = 0 ]] || ! grep -q "$2" <<<"$out"; then
    echo "bad  $1 does not refuse to start (exit code $code):"; tail -5 <<<"$out" | cut -c1-600; return 1
  fi
  echo "ok   $1 refuses: $(grep -oE "[^\"\\:]*$2[^\"\\]*" <<<"$out" | head -1 | cut -c1-300)"
}

refuses alertmanager "Nobody would hear about an alert"
compose up -d --wait postgres pgbouncer redis >/dev/null 2>&1
compose run --rm -T core-migrate </dev/null >/dev/null 2>&1
refuses core-platform "dev-integrations-allowed"
