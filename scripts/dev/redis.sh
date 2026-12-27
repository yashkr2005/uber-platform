#!/usr/bin/env bash
# redis.sh ARGS...: redis-cli inside the Redis container, as "admin", the login for people.
# The password goes through the environment: a command line is visible to every program.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
REDISCLI_AUTH=$(sed -n 's/^REDIS_PASSWORD_ADMIN=//p' infra/.env)
export REDISCLI_AUTH
tty=; [[ -t 0 && -t 1 ]] && tty=t
exec docker exec -i$tty -e REDISCLI_AUTH uber-redis redis-cli --tls --cacert /tls/ca.crt --user admin "$@"
