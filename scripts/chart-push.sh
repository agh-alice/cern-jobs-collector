#!/usr/bin/env bash
# Pushes the package that `make chart-package` has made into an OCI registry. Helm adds the chart's name to the address and
# takes its version as the tag, so it must not go beside the image: that has the same name.
#
#   CHART_REPOSITORY=oci://ghcr.io/... CONFIRM=yes scripts/chart-push.sh PACKAGE
#
# A version is never overwritten: who depends on it has its number in a Chart.lock, and that does not hold the content. If it
# is there with the same content there is nothing to do, and otherwise it is refused.
# Needs a login: helm registry login ghcr.io, or docker login, which Helm uses, too.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
package=${1:?usage: scripts/chart-push.sh PACKAGE}
[[ ${CHART_REPOSITORY-} == oci://?* ]] || die "CHART_REPOSITORY= has to begin with oci://, not: '${CHART_REPOSITORY-}'"
cd "$(dirname "$0")/.."
[ -f "$package" ] || die "no $package here: make chart-package"
[ -z "$(git status --porcelain -- charts)" ] || die "charts/ has changes that are in no commit"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/ours" "$work/theirs"
tar -xzf "$package" -C "$work/ours"
name=$(sed -n 's/^name: //p' "$work"/ours/*/Chart.yaml)
version=$(sed -n 's/^version: //p' "$work"/ours/*/Chart.yaml)
target=$CHART_REPOSITORY/$name
if error=$(helm pull "$target" --version "$version" --destination "$work" 2>&1); then
  tar -xzf "$work/$name-$version.tgz" -C "$work/theirs"
  diff -r "$work/theirs" "$work/ours" || die "$target $version is there already, with other content (above): take another version"
  echo "$target $version is there already, with the same content: nothing to do"
  exit
fi
says_missing "$error" || die "cannot ask the registry whether $target $version is there: $error"
echo "Pushes ${package##*/} into $CHART_REPOSITORY"
confirmed
helm push "$package" "$CHART_REPOSITORY"
