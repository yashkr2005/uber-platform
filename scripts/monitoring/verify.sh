#!/usr/bin/env bash
# =============================================================================
# verify.sh: checks the monitoring configuration without the running stack, in
# the same Prometheus and Alertmanager versions docker-compose.yml uses.
#
#  - both configurations are valid;
#  - every alert rule fires when it should and stays quiet when it should not
#    (infra/prometheus/alerts_test.yml), and no rule is without a test;
#  - the dashboards' JSON matches scripts/monitoring/dashboards.py;
#  - every alert has a runbook, and what it names exists (docs/RUNBOOKS.md).
#
# Usage: make monitoring-verify
# =============================================================================
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
export PATH="$PATH:$HOME/.docker/bin"
image() { sed -n "s/^ *image: *\(prom\/$1:.*\)$/\1/p" infra/docker-compose.yml; }
promtool() { docker run --rm --network none -v "$ROOT/infra/prometheus":/etc/prometheus:ro -v "$ROOT/infra/prometheus/copies.yml":/copies/copies.yml:ro --entrypoint promtool "$(image prometheus)" "$@"; }

promtool check config /etc/prometheus/prometheus.yml
promtool test rules /etc/prometheus/alerts_test.yml
docker run --rm --network none -v "$ROOT/infra/alertmanager":/cfg:ro --entrypoint amtool "$(image alertmanager)" \
  check-config /cfg/alertmanager.yml
# Real mail is only used in production, so a mistake there would show when it hurts.
alertmanager() { docker run --rm --network none -v "$ROOT/infra/alertmanager":/etc/alertmanager:ro --entrypoint sh "$@" "$(image alertmanager)" /etc/alertmanager/start.sh --version >/dev/null 2>&1; }
real=(-e STAND_INS=no -e ALERT_MAIL_TO=ops@example.com -e BREVO_SMTP_LOGIN=login -e MAIL_FROM=uber@example.com)
docker run --rm --network none -v "$ROOT/infra/alertmanager":/etc/alertmanager:ro --entrypoint sh "${real[@]}" -e BREVO_SMTP_KEY=not-a-real-key \
  "$(image alertmanager)" -ec 'sh /etc/alertmanager/start.sh --version >/dev/null 2>&1; amtool check-config /tmp/alertmanager.yml
    grep -q "smarthost: smtp-relay.brevo.com:587" /tmp/alertmanager.yml && grep -q "require_tls: true" /tmp/alertmanager.yml && [ "$(cat /tmp/smtp-key)" = not-a-real-key ]
    ! grep -q "not-a-real-key\|oncall@\|mailpit" /tmp/alertmanager.yml'
if alertmanager -e STAND_INS=no; then echo "Alertmanager starts in production although nobody would get its mail"; exit 1; fi
if alertmanager "${real[@]}"; then echo "Alertmanager starts without the key for real mail"; exit 1; fi
python3 scripts/monitoring/dashboards.py --check
python3 scripts/monitoring/runbooks.py

names() { sed -n "s/^ *- alert: *//p" infra/prometheus/alerts.yml; }
for alert in $(names); do
  grep -A3 "alertname: $alert\$" infra/prometheus/alerts_test.yml | grep -q "exp_alerts: *\$" ||
    { echo "$alert has no test in which it fires"; exit 1; }
  grep -A3 "alertname: $alert\$" infra/prometheus/alerts_test.yml | grep -q 'exp_alerts: \[\]' ||
    { echo "$alert has no test in which it stays quiet"; exit 1; }
done
echo "Monitoring configuration is valid; all $(names | wc -l | tr -d ' ') alert rules are tested."
