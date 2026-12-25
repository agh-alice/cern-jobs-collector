#!/usr/bin/env bash
# Pushes the image that build.sh has made, and prints its digest: that is what a deployment names.
#
#   IMAGE=name:tag REPOSITORY=ghcr.io/... VERSION=1.2.3 CONFIRM=yes scripts/push.sh
#
# A tag is never given twice: if it is there and made of the same commit, there is nothing to do, and otherwise it is refused.
# Needs a login: docker login ghcr.io (a token that may write packages; in a workflow, GITHUB_TOKEN).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
: "${IMAGE:?}" "${REPOSITORY:?}"
cd "$(dirname "$0")/.."
[[ ${VERSION-} =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "VERSION= is the tag it gets, such as 1.2.3 or a commit; not: '${VERSION-}'"
target=$REPOSITORY:$VERSION
made_of() { docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$1"; }
revision=$(made_of "$IMAGE") || die "no image $IMAGE here: make build"
[[ $revision =~ ^[0-9a-f]{40}$ ]] || die "$IMAGE is not made of a commit ('$revision'): commit, then make build"
[ -n "$(git for-each-ref --contains "$revision" refs/remotes refs/tags)" ] || die "$IMAGE is made of $revision, which is on no branch on GitHub: push the commit first"

if error=$(docker manifest inspect "$target" 2>&1 >/dev/null); then
  docker pull --quiet "$target" >/dev/null
  there=$(made_of "$target")
  [ "$there" = "$revision" ] || die "$target is there already, made of $there and not of $revision: take another version"
  echo "$target is there already, made of the same commit: nothing to do"
elif says_missing "$error"; then
  echo "Pushes $IMAGE, made of $revision, as $target"
  confirmed
  docker tag "$IMAGE" "$target"
  docker push "$target"
else
  die "cannot ask the registry whether $target is there: $error"
fi
digest=$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$target" | grep "^$REPOSITORY@") || die "docker names no digest for $target"
echo "$digest"
