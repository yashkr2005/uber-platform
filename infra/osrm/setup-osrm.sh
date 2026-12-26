#!/usr/bin/env bash
# =============================================================================
# setup-osrm.sh: builds the road map OSRM serves, once (about 7 minutes, plus
# the 546 MB download). Run it with `make osrm-map`.
#
#   1. download OpenStreetMap data of southern India (Geofabrik), a dated file
#      with a checked checksum: everybody gets the same map
#   2. cut out Bengaluru. The full file would need far more memory than Docker
#      has on a laptop
#   3. prepare it for OSRM's MLD algorithm (extract, partition, customize)
#
# Everything is built in a temporary folder and put in place at the end, so a
# run that was interrupted never leaves half a map behind.
# Map data: (c) OpenStreetMap contributors, ODbL.
# =============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
export PATH="$PATH:$HOME/.docker/bin"   # Docker Desktop's CLI location on macOS

SOURCE_URL="https://download.geofabrik.de/asia/india/southern-zone/southern-zone-260101.osm.pbf"
SOURCE_MD5="28fc4b5e4f569f50ac9dc45a98abaff5"
# West, south, east, north: the city, Electronic City, Whitefield and the airport.
# The same box is the service area in core-platform (uber.routing.area).
AREA="77.30,12.70,77.90,13.35"

DATA="$HERE/data"
WORK="$HERE/data/.building"
# The same image as the running service, so the prepared files always fit it.
OSRM_IMAGE=$(sed -n 's/^[[:space:]]*image:[[:space:]]*\(ghcr.io\/project-osrm\/osrm-backend:[^[:space:]]*\).*/\1/p' "$ROOT/infra/docker-compose.yml" | head -1)
[[ -n "$OSRM_IMAGE" ]] || { echo "No OSRM image in infra/docker-compose.yml" >&2; exit 1; }

if [[ -f "$DATA/map.osrm.properties" && "${1:-}" != "--force" ]]; then
  echo "The map is already there (infra/osrm/data). Build it again with: infra/osrm/setup-osrm.sh --force"
  exit 0
fi
mkdir -p "$WORK"

echo "1/3  Download the map data (546 MB)"
curl --fail --location --silent --show-error --retry 3 --continue-at - --output "$WORK/source.osm.pbf" "$SOURCE_URL"
if command -v md5sum >/dev/null; then sum=$(md5sum < "$WORK/source.osm.pbf"); else sum=$(md5 -q "$WORK/source.osm.pbf"); fi
if [[ "${sum%% *}" != "$SOURCE_MD5" ]]; then
  rm -f "$WORK/source.osm.pbf"
  echo "The download does not match its checksum; it was deleted. Run this again." >&2
  exit 1
fi

# Every step gets a memory limit: if one ever needs more, that step fails, not
# the database or another container that runs next to it.
step() {
  docker run --rm --memory 2500m --memory-swap 2500m -v "$WORK:/data" "$@" >"$WORK/log.txt" 2>&1 && return
  local code=$?
  tail -20 "$WORK/log.txt" >&2
  [[ $code -ne 137 ]] || echo "Out of memory: give Docker at least 4 GB, or stop other containers for a moment." >&2
  exit 1
}

echo "2/3  Cut out Bengaluru"
# complete_ways: a road that crosses the border is kept whole, not broken.
# renumber first: osmium keeps one bit for every node number up to the highest
# one, about 3 GB with the numbers of the whole world, a few MB with 1, 2, 3...
step debian:trixie-slim sh -ec "
  apt-get -qq update && apt-get -qq install -y --no-install-recommends osmium-tool
  osmium renumber --no-progress --overwrite -o /data/numbered.osm.pbf /data/source.osm.pbf
  osmium extract --no-progress --overwrite --strategy complete_ways --bbox $AREA -o /data/map.osm.pbf /data/numbered.osm.pbf
  rm /data/numbered.osm.pbf"

echo "3/3  Prepare it for routing"
osrm() { step --network none "$OSRM_IMAGE" "$@"; }
osrm osrm-extract -p /opt/car.lua /data/map.osm.pbf
osrm osrm-partition /data/map.osrm
osrm osrm-customize /data/map.osrm

chmod a+r "$WORK"/map.osrm*   # the server runs as "nobody"
rm -f "$DATA"/map.osrm*
mv "$WORK"/map.osrm* "$DATA/"
rm -f "$WORK/source.osm.pbf" "$WORK/map.osm.pbf" "$WORK/log.txt"
rmdir "$WORK"
echo "Done: $(du -sh "$DATA" | cut -f1 | tr -d ' ') in infra/osrm/data. Start it with: make up"
