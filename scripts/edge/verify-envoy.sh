#!/usr/bin/env bash
# =============================================================================
# verify-envoy.sh: tests infra/envoy/envoy.yaml for real. It starts the same
# Envoy image as docker-compose.yml with that exact file, puts two stub backends
# behind it (scripts/edge/stub), the global rate limit service with its own
# Redis and Jaeger, and runs scripts/edge/check against it: routing, request
# IDs, HTTPS, mTLS to the backends, security headers, traces, ID validation, path
# cleaning, untrusted headers, access tokens,
# timeouts, circuit breaker, local and global rate limits, priority load
# shedding, outlier detection, retries, WebSockets and the access log.
#
# Everything runs on a private Docker network that is removed afterwards; the
# local stack is not touched. Usage: make edge-verify
# To try a changed config before editing the real one:
#   ENVOY_CONFIG=/path/to/other.yaml scripts/edge/verify-envoy.sh
#   RATELIMIT_DIR=/path/to/dir-with-config/ scripts/edge/verify-envoy.sh
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export PATH="$PATH:$HOME/.docker/bin"   # Docker Desktop's CLI location on macOS

# Same images as the stack: read them from docker-compose.yml.
image() { sed -n "s/^[[:space:]]*image:[[:space:]]*\($1:[^[:space:]]*\).*/\1/p" "$ROOT/infra/docker-compose.yml" | head -1; }
ENVOY_IMAGE=$(image 'envoyproxy\/envoy')
RATELIMIT_IMAGE=$(image 'envoyproxy\/ratelimit')
JAEGER_IMAGE=$(image 'jaegertracing\/jaeger')
REDIS_IMAGE=$(image 'redis')   # the rate limit service's own Redis (redis-ratelimit)
GO_IMAGE=$(sed -n 's/^FROM \(golang:[^ ]*\).*/\1/p' "$ROOT/services/location-gateway/Dockerfile")
for i in "$ENVOY_IMAGE" "$RATELIMIT_IMAGE" "$REDIS_IMAGE" "$JAEGER_IMAGE"; do
  [[ -n "$i" ]] || { echo "An image is missing from infra/docker-compose.yml" >&2; exit 1; }
done

RUN_ID="edge-test-$$"
# A fresh test signing key per run: the stubs serve its public half as JWKS
# (like core-platform), the checker signs tokens with it.
KEYS_DIR="$(mktemp -d)"
GO_BASE=(-v "$ROOT/scripts/edge:/src:ro" -w /src -v uber-go:/go -e GOCACHE=/go/.cache/go-build)
GO=("${GO_BASE[@]}" -v "$KEYS_DIR:/keys:ro" -v "$RUN_ID-tls:/tls:ro" "$GO_IMAGE")
ENVOY_CONFIG="${ENVOY_CONFIG:-$ROOT/infra/envoy/envoy.yaml}"
ENVOY_CONF=(-v "$ENVOY_CONFIG:/etc/envoy/envoy.yaml:ro" -v "$ROOT/infra/envoy/tls:/etc/envoy/tls:ro"
  --mount "type=volume,src=$RUN_ID-tls,dst=/tls,volume-subpath=ours/envoy,readonly")
RATELIMIT_DIR="${RATELIMIT_DIR:-$ROOT/infra/ratelimit}"

# Certificates from the same script as the stack's (infra/tls/issue.sh), in a volume of
# their own: ours/NAME, and strangers/NAME with the same names from another authority.
issue() {   # FOLDER "NAME ..." [VARIABLE=VALUE ...]
  local folder=$1 services=() name
  for name in $2; do services+=("$name=$([[ $name == envoy ]] && echo 101 || echo 0)"); done
  docker run --rm --network none -v "$RUN_ID-tls:/all" -v "$ROOT/infra/tls/issue.sh:/issue.sh:ro" -e SERVICES="${services[*]}" "${@:3}" \
    "$GO_IMAGE" sh -c "mkdir -p /all/$folder /all/$folder-authority && ln -s /all/$folder /certs && ln -s /all/$folder-authority /authority && sh /issue.sh"
}

cleanup() {
  docker rm -f "$RUN_ID-early" "$RUN_ID-check-3" "$RUN_ID-door" "$RUN_ID-check" "$RUN_ID-check-2" "$RUN_ID-envoy" "$RUN_ID-stub-a" "$RUN_ID-stub-b" "$RUN_ID-stub-c" \
    "$RUN_ID-ratelimit" "$RUN_ID-redis" "$RUN_ID-jaeger" >/dev/null 2>&1 || true
  docker network rm "$RUN_ID" "$RUN_ID-b" >/dev/null 2>&1 || true
  docker volume rm "$RUN_ID-tls" >/dev/null 2>&1 || true
  rm -f "$KEYS_DIR/signing.pem" "$KEYS_DIR/jwks.json" "$KEYS_DIR/early"
  rmdir "$KEYS_DIR" 2>/dev/null || true
}
trap cleanup EXIT

issue ours "envoy core-platform location-gateway" >/dev/null
issue strangers "core-platform location-gateway" >/dev/null

echo "Envoy config ($ENVOY_IMAGE)"
docker run --rm "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" envoy --mode validate -c /etc/envoy/envoy.yaml --log-level error >/dev/null
printf '  \033[32mPASS\033[0m  envoy --mode validate accepts %s\n' "${ENVOY_CONFIG#"$ROOT"/}"

docker run --rm "${GO_BASE[@]}" -v "$KEYS_DIR:/keys" "$GO_IMAGE" go run ./check -make-keys /keys

docker network create "$RUN_ID" >/dev/null
docker network create "$RUN_ID-b" >/dev/null

# Meanwhile another Envoy, in a network without core-platform: it never gets the public keys.
docker run -d --name "$RUN_ID-early" --network "$RUN_ID-b" --network-alias envoy-early "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" >/dev/null
docker run --rm --name "$RUN_ID-check-3" --network "$RUN_ID-b" "${GO[@]}" go run ./check -phase no-keys >"$KEYS_DIR/early" 2>&1 &
early=$!

# The global rate limit service with its own Redis, set up as in docker-compose.yml.
docker run -d --name "$RUN_ID-redis" --network "$RUN_ID" --network-alias redis "$REDIS_IMAGE" >/dev/null
docker run -d --name "$RUN_ID-ratelimit" --network "$RUN_ID" --network-alias ratelimit \
  -e REDIS_SOCKET_TYPE=tcp -e REDIS_URL=redis:6379 -e RUNTIME_ROOT=/data -e RUNTIME_SUBDIRECTORY=ratelimit \
  -e RUNTIME_WATCH_ROOT=false -e RUNTIME_IGNOREDOTFILES=true -e USE_STATSD=false -e LOG_FORMAT=json \
  -v "$RATELIMIT_DIR:/data/ratelimit:ro" "$RATELIMIT_IMAGE" >/dev/null
# Envoy sends its spans here; the checker reads them back.
docker run -d --name "$RUN_ID-jaeger" --network "$RUN_ID" --network-alias jaeger "$JAEGER_IMAGE" >/dev/null
# Three pods, each of them core-platform (:8080) and location-gateway (:8090).
# Stub b's /api/flaky is broken (outlier detection). The checker tells single
# pods to refuse connections or to leave, by their own names stub-a, b and c.
docker run -d --name "$RUN_ID-stub-a" --network "$RUN_ID" \
  --network-alias core-platform --network-alias location-gateway --network-alias stub-a \
  -e STUB_INSTANCE=a -e STUB_JWKS=/keys/jwks.json "${GO[@]}" go run ./stub >/dev/null
docker run -d --name "$RUN_ID-stub-b" --network "$RUN_ID" \
  --network-alias core-platform --network-alias location-gateway --network-alias stub-b \
  -e STUB_INSTANCE=b -e STUB_FLAKY=true -e STUB_JWKS=/keys/jwks.json "${GO[@]}" go run ./stub >/dev/null
docker run -d --name "$RUN_ID-stub-c" --network "$RUN_ID" \
  --network-alias core-platform --network-alias location-gateway --network-alias stub-c \
  -e STUB_INSTANCE=c -e STUB_JWKS=/keys/jwks.json "${GO[@]}" go run ./stub >/dev/null

# Envoy starts only once every stub listens: connection errors before that
# would count towards outlier detection and skew the test.
stubs_up() { for s in a b c; do docker logs "$RUN_ID-stub-$s" 2>&1 | grep -q listening || return 1; done; }
for _ in $(seq 1 180); do stubs_up && break; sleep 1; done
stubs_up || { docker logs "$RUN_ID-stub-a"; echo "stubs did not start" >&2; exit 1; }
for _ in $(seq 1 30); do docker logs "$RUN_ID-ratelimit" 2>&1 | grep -q "Listening for gRPC" && break; sleep 1; done

# Envoy also joins a second network as envoy-b, and so does the checker:
# requests through envoy-b come from a second client address. ENVOY_CPUS=0.5 makes a small
# machine of it: opening encrypted connections takes longer there, and bursts have to wait.
docker run -d --name "$RUN_ID-envoy" ${ENVOY_CPUS:+--cpus "$ENVOY_CPUS"} --network "$RUN_ID" --network-alias envoy "${ENVOY_CONF[@]}" "$ENVOY_IMAGE" >/dev/null
docker network connect --alias envoy-b "$RUN_ID-b" "$RUN_ID-envoy"
# Envoy's admin page is only for Envoy's own container, and this is the real file. The
# checker needs its counters: a door inside that container's network, on :9903.
docker run -d --name "$RUN_ID-door" --network "container:$RUN_ID-envoy" "${GO[@]}" go run ./check -admin-door >/dev/null

status=0
docker create --name "$RUN_ID-check" --network "$RUN_ID" "${GO[@]}" go run ./check >/dev/null
docker network connect "$RUN_ID-b" "$RUN_ID-check"
docker start -a "$RUN_ID-check" || status=$?

# Envoy writes its own messages to stderr: none may be a warning or error.
# (Checked before the next phase, which stops services on purpose.)
warnings=$(docker logs "$RUN_ID-envoy" 2>&1 >/dev/null | grep -E '\]\[(warning|error|critical)\]' || true)
if [[ -n "$warnings" ]]; then
  printf '\033[31mEnvoy logged warnings or errors:\033[0m\n%s\n' "$warnings"
  status=1
fi

# Phase 2: the global rate limit service goes away, and Jaeger too. Envoy must
# fail open, and priority load shedding (normally hidden behind the login limit)
# can be seen.
docker stop -t 2 "$RUN_ID-ratelimit" "$RUN_ID-jaeger" >/dev/null
# Envoy's certificate is renewed meanwhile (91 days left is always "soon" for one of 90).
issue ours envoy -e CERT_RENEW_DAYS=91 | grep -q "^envoy: new" || { echo "the certificate was not renewed" >&2; status=1; }
docker create --name "$RUN_ID-check-2" --network "$RUN_ID" "${GO[@]}" go run ./check -phase ratelimit-down >/dev/null
docker network connect "$RUN_ID-b" "$RUN_ID-check-2"
docker start -a "$RUN_ID-check-2" || status=$?

wait "$early" || status=1
cat "$KEYS_DIR/early"

# Access-log lines go to stdout, written out every 10 s; stopping Envoy writes
# the rest, so the log is complete before it is checked.
docker stop -t 10 "$RUN_ID-envoy" >/dev/null
docker logs "$RUN_ID-envoy" 2>/dev/null | docker run --rm -i "${GO[@]}" go run ./check -access-log || status=$?
exit "$status"
