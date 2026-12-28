#!/usr/bin/env bash
# =============================================================================
# publish-images.sh: sends our two images to a registry, as they were tested.
#
# Nothing is built here. CI has tested two images; whoever builds "the same" ones again gets
# others, with whatever has changed on the internet since then. So the tested ones are handed
# over in a file, together with their IDs, and only these are sent.
#
#   publish-images.sh pack FOLDER                    after the tests: writes images.tar.zst and images.txt
#   publish-images.sh send FOLDER REGISTRY VERSION   loads them, compares the IDs, sends them as
#                                                    REGISTRY/core-platform:VERSION and :main
#   publish-images.sh tidy OWNER PACKAGE KEEP        GitHub's registry: deletes all but the newest KEEP
#
# Start a published version: make prod-up IMAGES=REGISTRY VERSION=VERSION
# =============================================================================
set -euo pipefail

OURS=(core-platform location-gateway)
ids() { for name in "${OURS[@]}"; do echo "$name $(docker image inspect -f '{{.Id}}' "uber/$name:local")"; done; }

case "${1:-}" in
  pack)
    ids > "$2/images.txt"
    docker save "${OURS[@]/#/uber/}" | zstd -q -T0 -f -o "$2/images.tar.zst"   # without a tag: all of them, and there is only :local
    cat "$2/images.txt"; du -h "$2/images.tar.zst"
    ;;
  send)
    zstd -dc "$2/images.tar.zst" | docker load -q
    diff "$2/images.txt" <(ids) || { echo "These are not the images that were tested." >&2; exit 1; }
    for name in "${OURS[@]}"; do
      user=$(docker image inspect -f '{{.Config.User}}' "uber/$name:local")
      [[ $user = 65532* ]] || { echo "$name would run as '$user', not as a user without rights." >&2; exit 1; }
      for tag in "$4" main; do
        docker tag "uber/$name:local" "$3/$name:$tag"
        docker push -q "$3/$name:$tag"
      done
      docker image inspect -f '{{index .RepoDigests 0}}' "$3/$name:$4"
      # Whoever goes back to this version some night must get this image, so it is fetched once now.
      docker image rm "$3/$name:$4" "$3/$name:main" >/dev/null
      docker pull -q "$3/$name:$4" >/dev/null
      [[ $(docker image inspect -f '{{.Id}}' "$3/$name:$4") = "$(sed -n "s/^$name //p" "$2/images.txt")" ]] ||
        { echo "$name comes back from the registry as another image." >&2; exit 1; }
    done
    ;;
  tidy)
    # One push leaves one version; ":main" is a second name of the newest.
    gh api --paginate "/users/$2/packages/container/${3//\//%2F}/versions" -q '.[] | [.created_at, .id] | @tsv' | sort -r | tail -n "+$(($4 + 1))" | cut -f2 |
      while read -r id; do gh api -X DELETE "/users/$2/packages/container/${3//\//%2F}/versions/$id" && echo "deleted version $id of $3"; done
    ;;
  *) sed -n '3,17p' "$0"; exit 2 ;;
esac
