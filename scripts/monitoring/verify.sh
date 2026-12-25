#!/usr/bin/env bash
# =============================================================================
# verify.sh: checks the monitoring configuration without the running stack, in
# the same Prometheus and Alertmanager versions docker-compose.yml uses.
#
#  - both configurations are valid;
#  - every alert rule fires when it should and stays quiet when it should not
#    (infra/prometheus/alerts_test.yml), and no rule is without a test;
#  - the dashboards' JSON matches scripts/monitoring/dashboards.py.
#
# Usage: make monitoring-verify
# =============================================================================
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
export PATH="$PATH:$HOME/.docker/bin"
image() { sed -n "s/^ *image: *\(prom\/$1:.*\)$/\1/p" infra/docker-compose.yml; }
promtool() { docker run --rm --network none -v "$ROOT/infra/prometheus":/etc/prometheus:ro --entrypoint promtool "$(image prometheus)" "$@"; }

promtool check config /etc/prometheus/prometheus.yml
promtool test rules /etc/prometheus/alerts_test.yml
docker run --rm --network none -v "$ROOT/infra/alertmanager":/cfg:ro --entrypoint amtool "$(image alertmanager)" \
  check-config /cfg/alertmanager.yml
python3 scripts/monitoring/dashboards.py --check

names() { sed -n "s/^ *- alert: *//p" infra/prometheus/alerts.yml; }
for alert in $(names); do
  grep -A3 "alertname: $alert\$" infra/prometheus/alerts_test.yml | grep -q "exp_alerts: *\$" ||
    { echo "$alert has no test in which it fires"; exit 1; }
  grep -A3 "alertname: $alert\$" infra/prometheus/alerts_test.yml | grep -q 'exp_alerts: \[\]' ||
    { echo "$alert has no test in which it stays quiet"; exit 1; }
done
echo "Monitoring configuration is valid; all $(names | wc -l | tr -d ' ') alert rules are tested."
