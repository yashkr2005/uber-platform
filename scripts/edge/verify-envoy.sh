#!/usr/bin/env bash
# =============================================================================
# verify-envoy.sh: tests infra/envoy/envoy.yaml for real. It starts the same
# Envoy image as docker-compose.yml with that exact file, puts two stub backends
# behind it (scripts/edge/stub), and runs scripts/edge/check against it:
# routing, request IDs, path cleaning, untrusted headers, timeouts, circuit
# breaker, outlier detection, WebSockets and the access log.
#
# Everything runs on a private Docker network that is removed afterwards; the
# local stack is not touched. Usage: make edge-verify
# To try a changed config before editing the real one:
#   ENVOY_CONFIG=/path/to/other.yaml scripts/edge/verify-envoy.sh
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export PATH="$PATH:$HOME/.docker/bin"   # Docker Desktop's CLI location on macOS

# Same Envoy version as the stack: read it from docker-compose.yml.
ENVOY_IMAGE=$(sed -n 's/^[[:space:]]*image:[[:space:]]*\(envoyproxy\/envoy:[^[:space:]]*\).*/\1/p' "$ROOT/infra/docker-compose.yml" | head -1)
GO_IMAGE="${GO_IMAGE:-golang:1.27.5-trixie}"
[[ -n "$ENVOY_IMAGE" ]] || { echo "No envoyproxy/envoy image in infra/docker-compose.yml" >&2; exit 1; }

RUN_ID="edge-test-$$"
GO=(-v "$ROOT/scripts/edge:/src:ro" -w /src -v uber-go:/go -e GOCACHE=/go/.cache/go-build "$GO_IMAGE")
ENVOY_CONFIG="${ENVOY_CONFIG:-$ROOT/infra/envoy/envoy.yaml}"
ENVOY_CONF=(-v "$ENVOY_CONFIG:/etc/envoy/envoy.yaml:ro")

cleanup() {
  docker rm -f "$RUN_ID-envoy" "$RUN_ID-stub-a" "$RUN_ID-stub-b" >/dev/null 2>&1 || true
  docker network rm "$RUN_ID" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "Envoy config ($ENVOY_IMAGE)"
docker run --rm "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" envoy --mode validate -c /etc/envoy/envoy.yaml --log-level error >/dev/null
printf '  \033[32mPASS\033[0m  envoy --mode validate accepts %s\n' "${ENVOY_CONFIG#"$ROOT"/}"

docker network create "$RUN_ID" >/dev/null
# Stub a answers as core-platform AND location-gateway; stub b is a second
# core-platform pod whose /api/flaky is broken (for outlier detection).
docker run -d --name "$RUN_ID-stub-a" --network "$RUN_ID" \
  --network-alias core-platform --network-alias location-gateway \
  -e STUB_INSTANCE=a "${GO[@]}" go run ./stub >/dev/null
docker run -d --name "$RUN_ID-stub-b" --network "$RUN_ID" --network-alias core-platform \
  -e STUB_INSTANCE=b -e STUB_FLAKY=true "${GO[@]}" go run ./stub >/dev/null

# Envoy starts only once both stubs listen: connection errors before that
# would count towards outlier detection and skew the test.
for _ in $(seq 1 180); do
  docker logs "$RUN_ID-stub-a" 2>&1 | grep -q listening && docker logs "$RUN_ID-stub-b" 2>&1 | grep -q listening && break
  sleep 1
done
docker logs "$RUN_ID-stub-b" 2>&1 | grep -q listening || { docker logs "$RUN_ID-stub-b"; echo "stubs did not start" >&2; exit 1; }

docker run -d --name "$RUN_ID-envoy" --network "$RUN_ID" --network-alias envoy "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" >/dev/null

status=0
docker run --rm --network "$RUN_ID" "${GO[@]}" go run ./check || status=$?

# Envoy writes access-log lines to stdout and its own messages to stderr.
docker logs "$RUN_ID-envoy" 2>/dev/null | docker run --rm -i "${GO[@]}" go run ./check -access-log || status=$?

warnings=$(docker logs "$RUN_ID-envoy" 2>&1 >/dev/null | grep -E '\]\[(warning|error|critical)\]' || true)
if [[ -n "$warnings" ]]; then
  printf '\033[31mEnvoy logged warnings or errors:\033[0m\n%s\n' "$warnings"
  status=1
fi
exit "$status"
