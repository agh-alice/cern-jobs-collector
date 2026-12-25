#!/usr/bin/env bash
# Whether anybody can fetch the image without a login: a new package in GitHub's registry is private, and then no cluster can.
#
#   scripts/image-public.sh ghcr.io/...:1.2.3
set -euo pipefail
. "$(dirname "$0")/lib.sh"
image=${1:?usage: scripts/image-public.sh IMAGE}
nobody=$(mktemp -d) # an empty configuration: no login
trap 'rm -rf "$nobody"' EXIT
docker --config "$nobody" manifest inspect "$image" >/dev/null || die "$image cannot be fetched without a login, or is not there. On GitHub: the package, its settings, visibility"
echo "Anybody can fetch $image"
