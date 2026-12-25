#!/usr/bin/env bash
# Builds both images, IMAGE and the collector's own, IMAGE-collector, and writes into each which commit it is made of;
# push.sh goes by that. Once an image ran in production
# whose source is in no commit (docs/decisions/0001-one-repository-for-both.md).
#
#   IMAGE=name:tag scripts/build.sh
set -euo pipefail
. "$(dirname "$0")/lib.sh"
: "${IMAGE:?}"
cd "$(dirname "$0")/.."
revision=$(git rev-parse HEAD)
# files that git does not know get into the image, too
[ -z "$(git status --porcelain -- src Dockerfile .dockerignore)" ] || revision=$revision-changed
labels=(--label "org.opencontainers.image.revision=$revision" --label org.opencontainers.image.source=https://github.com/agh-alice/cern-jobs-collector)
docker build --tag "$IMAGE" "${labels[@]}" .
docker build --target collector --tag "$IMAGE-collector" "${labels[@]}" .
echo "$IMAGE and $IMAGE-collector, made of $revision"
