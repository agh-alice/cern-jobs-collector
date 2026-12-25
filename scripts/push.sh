#!/usr/bin/env bash
# Pushes the images that build.sh has made, and prints their digests: those are what a deployment names. IMAGE goes to
# REPOSITORY:VERSION, the collector's own, IMAGE-collector, to REPOSITORY:VERSION-collector. The large one's digest comes last.
#
#   IMAGE=name:tag REPOSITORY=ghcr.io/... VERSION=1.2.3 CONFIRM=yes scripts/push.sh
#
# A tag is never given twice: if it is there and made of the same commit, there is nothing to do, and otherwise it is refused.
# Needs a login: docker login ghcr.io (a token that may write packages; in a workflow, GITHUB_TOKEN).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
: "${IMAGE:?}" "${REPOSITORY:?}"
cd "$(dirname "$0")/.."
# a tag may have 128 characters, and "-collector" is added to one of them
[[ ${VERSION-} =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,117}$ ]] || die "VERSION= is the tag it gets, such as 1.2.3 or a commit; not: '${VERSION-}'"
made_of() { docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$1"; }

images=("$IMAGE-collector" "$IMAGE")
targets=("$REPOSITORY:$VERSION-collector" "$REPOSITORY:$VERSION")
new=() # which of them the registry does not have yet; both are looked at before anything is pushed
for i in 0 1; do
  image=${images[i]} target=${targets[i]}
  revision=$(made_of "$image") || die "no image $image here: make build"
  [[ $revision =~ ^[0-9a-f]{40}$ ]] || die "$image is not made of a commit ('$revision'): commit, then make build"
  [ -n "$(git for-each-ref --contains "$revision" refs/remotes refs/tags)" ] || die "$image is made of $revision, which is on no branch on GitHub: push the commit first"
  if error=$(docker manifest inspect "$target" 2>&1 >/dev/null); then
    docker pull --quiet "$target" >/dev/null
    there=$(made_of "$target")
    [ "$there" = "$revision" ] || die "$target is there already, made of $there and not of $revision: take another version"
    echo "$target is there already, made of the same commit: nothing to do"
  elif says_missing "$error"; then
    echo "Pushes $image, made of $revision, as $target"
    new+=("$i")
  else
    die "cannot ask the registry whether $target is there: $error"
  fi
done
if ((${#new[@]})); then
  confirmed
  for i in "${new[@]}"; do
    docker tag "${images[i]}" "${targets[i]}"
    docker push "${targets[i]}"
  done
fi
for target in "${targets[@]}"; do
  digest=$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$target" | grep "^$REPOSITORY@") || die "docker names no digest for $target"
  echo "$digest"
done
