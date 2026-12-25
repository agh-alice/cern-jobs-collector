#!/usr/bin/env bash
# Pushes the image that build.sh has made, and prints its digest: that is what a deployment names.
#
#   IMAGE=name:tag REPOSITORY=ghcr.io/... VERSION=1.2.3 CONFIRM=yes scripts/push.sh
#
# Needs a login: docker login ghcr.io (a token that may write packages; in a workflow, GITHUB_TOKEN).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
: "${IMAGE:?}" "${REPOSITORY:?}"
cd "$(dirname "$0")/.."
[[ ${VERSION-} =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "VERSION= is the tag it gets, such as 1.2.3 or a commit; not: '${VERSION-}'"
revision=$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$IMAGE") || die "no image $IMAGE here: make build"
[[ $revision =~ ^[0-9a-f]{40}$ ]] || die "$IMAGE is not made of a commit ('$revision'): commit, then make build"
[ -n "$(git for-each-ref --contains "$revision" refs/remotes refs/tags)" ] || die "$IMAGE is made of $revision, which is on no branch on GitHub: push the commit first"
echo "Pushes $IMAGE, made of $revision, as $REPOSITORY:$VERSION"
confirmed
docker tag "$IMAGE" "$REPOSITORY:$VERSION"
docker push "$REPOSITORY:$VERSION"
digest=$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$REPOSITORY:$VERSION" | grep "^$REPOSITORY@") || die "pushed, but docker names no digest for it"
echo "$digest"
