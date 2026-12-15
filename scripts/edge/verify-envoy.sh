#!/usr/bin/env bash
# =============================================================================
# verify-envoy.sh: tests infra/envoy/envoy.yaml for real. It starts the same
# Envoy image as docker-compose.yml with that exact file, puts two stub backends
# behind it (scripts/edge/stub), and runs scripts/edge/check against it:
# routing, request IDs, ID validation, path cleaning, untrusted headers,
# timeouts, circuit breaker, rate limiting, outlier detection, retries,
# WebSockets and the access log.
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
  docker rm -f "$RUN_ID-check" "$RUN_ID-envoy" "$RUN_ID-stub-a" "$RUN_ID-stub-b" "$RUN_ID-stub-c" >/dev/null 2>&1 || true
  docker network rm "$RUN_ID" "$RUN_ID-b" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "Envoy config ($ENVOY_IMAGE)"
docker run --rm "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" envoy --mode validate -c /etc/envoy/envoy.yaml --log-level error >/dev/null
printf '  \033[32mPASS\033[0m  envoy --mode validate accepts %s\n' "${ENVOY_CONFIG#"$ROOT"/}"

docker network create "$RUN_ID" >/dev/null
docker network create "$RUN_ID-b" >/dev/null
# Three core-platform pods. Stub a also answers as location-gateway; stub b's
# /api/flaky is broken (outlier detection); stub c can be told to refuse
# connections (retries), so it is also reachable as stub-c.
docker run -d --name "$RUN_ID-stub-a" --network "$RUN_ID" \
  --network-alias core-platform --network-alias location-gateway \
  -e STUB_INSTANCE=a "${GO[@]}" go run ./stub >/dev/null
docker run -d --name "$RUN_ID-stub-b" --network "$RUN_ID" --network-alias core-platform \
  -e STUB_INSTANCE=b -e STUB_FLAKY=true "${GO[@]}" go run ./stub >/dev/null
docker run -d --name "$RUN_ID-stub-c" --network "$RUN_ID" --network-alias core-platform --network-alias stub-c \
  -e STUB_INSTANCE=c "${GO[@]}" go run ./stub >/dev/null

# Envoy starts only once every stub listens: connection errors before that
# would count towards outlier detection and skew the test.
stubs_up() { for s in a b c; do docker logs "$RUN_ID-stub-$s" 2>&1 | grep -q listening || return 1; done; }
for _ in $(seq 1 180); do stubs_up && break; sleep 1; done
stubs_up || { docker logs "$RUN_ID-stub-a"; echo "stubs did not start" >&2; exit 1; }

# Envoy also joins a second network as envoy-b, and so does the checker:
# requests through envoy-b come from a second client address.
docker run -d --name "$RUN_ID-envoy" --network "$RUN_ID" --network-alias envoy "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" >/dev/null
docker network connect --alias envoy-b "$RUN_ID-b" "$RUN_ID-envoy"

status=0
docker create --name "$RUN_ID-check" --network "$RUN_ID" "${GO[@]}" go run ./check >/dev/null
docker network connect "$RUN_ID-b" "$RUN_ID-check"
docker start -a "$RUN_ID-check" || status=$?

# Envoy writes its own messages to stderr: none may be a warning or error.
# (Checked before stopping it, because stopping logs "caught ENVOY_SIGTERM".)
warnings=$(docker logs "$RUN_ID-envoy" 2>&1 >/dev/null | grep -E '\]\[(warning|error|critical)\]' || true)
if [[ -n "$warnings" ]]; then
  printf '\033[31mEnvoy logged warnings or errors:\033[0m\n%s\n' "$warnings"
  status=1
fi

# Access-log lines go to stdout, written out every 10 s; stopping Envoy writes
# the rest, so the log is complete before it is checked.
docker stop -t 10 "$RUN_ID-envoy" >/dev/null
docker logs "$RUN_ID-envoy" 2>/dev/null | docker run --rm -i "${GO[@]}" go run ./check -access-log || status=$?
exit "$status"
