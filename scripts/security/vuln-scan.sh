#!/usr/bin/env bash
# =============================================================================
# vuln-scan.sh: looks for known vulnerabilities in everything that runs, with
# Grype and its database of today.
#
#  - core-platform with all its libraries: fails on High and Critical;
#  - the images of our two services, if they are built (make images): the same;
#  - every image of infra/docker-compose.yml: fails on Critical.
#
# Only findings with a fix count: for those there is something to do. We cannot
# rebuild the images of others, so their "High" ones are counted, not fatal.
# Exceptions, each with its reason, are in .grype.yaml.
# (location-gateway: make gateway-vuln, which also knows what code is reached.)
#
# Usage: make vuln-scan              (needs core-platform's jar: make core-test)
#        make vuln-scan ONLY=ours    our two images and nothing else
# =============================================================================
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
export PATH="$PATH:$HOME/.docker/bin"
GRYPE=anchore/grype:v0.124.0@sha256:4a04a5aa499cf7b31034a7a64adc098d642ab35b76535db878503dfacf8e9a77
# make core-test builds in a volume, ./mvnw (as on GitHub) in the project folder.
BUILD=$PWD/services/core-platform/target
if docker volume inspect uber-target-core-test >/dev/null 2>&1; then BUILD=uber-target-core-test; fi
VERSION=$(grep -A 2 '<artifactId>core-platform</artifactId>' services/core-platform/pom.xml | sed -n 's/.*<version>\(.*\)<.*/\1/p')
JAR=/build/core-platform-$VERSION.jar

# The database (4 GB unpacked) stays in a volume; Grype checks if it is of today.
# (The Docker socket: images that are here already need no download.)
grype() {
  docker run --rm -v uber-grype:/cache -e GRYPE_DB_CACHE_DIR=/cache -e GRYPE_CHECK_FOR_APP_UPDATE=false "${@:2}" \
    -v "$PWD":/repo:ro -v "$BUILD":/build:ro -v /var/run/docker.sock:/var/run/docker.sock --user 0 -w /repo "$GRYPE" $1
}

# scan WHAT LEVEL: one line when it is fine, the table when it is not, the reason when it did not work.
scan() {
  local out what=$1 level=$2
  if out=$(grype "$what --only-fixed --fail-on $level --quiet --output table" 2>&1); then
    echo "ok   ${what#*:} ($(grep -c ' High ' <<<"$out" || true) fixable High)"
  elif ! grep -q '^NAME' <<<"$out"; then   # no table: Grype found nothing because it could not look
    printf 'bad  %s was not scanned:\n%s\n' "${what#*:}" "$(tail -4 <<<"$out")"
    return 1
  else
    printf 'bad  %s\n%s\n' "${what#*:}" "$(grep -E "^NAME| Critical |$([[ $level = high ]] && echo ' High |')rror" <<<"$out")"
    return 1
  fi
}

if [[ "${1:-}" = --one ]]; then   # for xargs below
  if docker image inspect "$2" >/dev/null 2>&1; then scan "docker:$2" critical; else scan "registry:$2" critical; fi
  exit
fi

# Without --quiet, which would hide the reason too (mostly: no internet).
if ! update=$(grype "db update" 2>&1); then
  printf 'Cannot get the database of known vulnerabilities, so nothing was scanned:\n%s\n' "$(tail -3 <<<"$update")" >&2
  exit 1
fi
failed=0
for image in uber/core-platform:local uber/location-gateway:local; do
  if docker image inspect $image >/dev/null 2>&1; then scan "docker:$image" high || failed=1
  elif [[ "${ONLY:-}" = ours ]]; then echo "bad  $image is not built: make images"; failed=1; fi
done
[[ "${ONLY:-}" = ours ]] && exit $failed
scan "file:$JAR" high || failed=1
if moving=$(grep -E '^ *image:' infra/docker-compose.yml | grep -v '@sha256:'); then
  printf 'bad  without a checksum, so somebody else decides what runs here:\n%s\n' "$moving"; failed=1
fi
sed -n 's/^ *image: *\([^ #]*\).*/\1/p' infra/docker-compose.yml | sort -u | xargs -P "${JOBS:-2}" -n 1 "$0" --one || failed=1
[[ $failed = 0 ]] && echo "No known vulnerability with a fix that would have to be fixed first." ||
  { echo "Update what is listed as bad. If there is no newer version, .grype.yaml takes exceptions, with a reason."; exit 1; }
