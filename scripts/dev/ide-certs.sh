#!/usr/bin/env bash
# ide-certs.sh: copies the certificates of our two services out of Docker, for a service
# started in an IDE, and prints what to set there. Git ignores the folder, and only you can
# read it. (`make core-run` and `make gateway-run` need none of this.)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
umask 077
image=$(sed -n 's/^ *image: *\(redis:[^ ]*\).*/\1/p' infra/docker-compose.yml | head -1)   # any image with a "cat" that is here already
for service in core-platform location-gateway; do
  dir=$PWD/infra/tls/ide/$service
  mkdir -p "$dir"
  for file in ca.crt tls.crt tls.key; do
    docker run --rm -v "uber-platform_tls_${service//-/_}:/tls:ro" --user 0 --entrypoint cat "$image" "/tls/$file" > "$dir/$file"
  done
  echo "$service: TLS_DIR=$dir"
done
